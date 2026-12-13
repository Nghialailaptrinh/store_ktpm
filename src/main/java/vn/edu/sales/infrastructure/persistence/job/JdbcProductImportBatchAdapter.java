package vn.edu.sales.infrastructure.persistence.job;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.sales.application.port.out.ProductImportBatchPort;
import vn.edu.sales.infrastructure.persistence.ReadWriteRoutingDataSource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Repository
public class JdbcProductImportBatchAdapter implements ProductImportBatchPort {
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;

    public JdbcProductImportBatchAdapter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.namedJdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    @Override
    public Set<String> findExistingSkus(List<String> normalizedSkus) {
        if (normalizedSkus == null || normalizedSkus.isEmpty()) {
            return Set.of();
        }
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            MapSqlParameterSource params = new MapSqlParameterSource("skus", normalizedSkus);
            return new HashSet<>(namedJdbc.queryForList(
                    "SELECT sku FROM products WHERE sku IN (:skus)",
                    params,
                    String.class
            ));
        });
    }

    @Override
    public Set<String> findSkusAlreadyImportedByJob(String jobId, List<String> normalizedSkus) {
        if (normalizedSkus == null || normalizedSkus.isEmpty()) {
            return Set.of();
        }
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("jobId", jobId)
                    .addValue("skus", normalizedSkus);
            return new HashSet<>(namedJdbc.queryForList(
                    "SELECT sku FROM import_job_committed_skus WHERE job_id = :jobId AND sku IN (:skus)",
                    params,
                    String.class
            ));
        });
    }

    @Override
    @Transactional
    public Set<String> insertBatchWithOpeningMovements(
            String jobId,
            Long actorUserId,
            List<NormalizedImportProduct> batch
    ) {
        if (batch == null || batch.isEmpty()) {
            return Set.of();
        }
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Timestamp now = Timestamp.from(Instant.now());
            Boolean batchInsertedCleanly = jdbc.execute((java.sql.Connection conn) -> {
                java.sql.Savepoint sp = conn.setSavepoint("import_batch_sp");
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO products (
                            sku, name, description, price, stock_quantity, status, version, created_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?)
                        """)) {
                    for (NormalizedImportProduct row : batch) {
                        ps.setString(1, row.sku());
                        ps.setString(2, row.name());
                        ps.setString(3, row.description());
                        ps.setBigDecimal(4, row.price());
                        ps.setInt(5, row.stockQuantity());
                        ps.setString(6, row.status().name());
                        ps.setTimestamp(7, now);
                        ps.setTimestamp(8, now);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                    conn.releaseSavepoint(sp);
                    return Boolean.TRUE;
                } catch (java.sql.SQLException concurrentRace) {
                    conn.rollback(sp);
                    return Boolean.FALSE;
                }
            });
            if (!Boolean.TRUE.equals(batchInsertedCleanly)) {
                // Rare concurrent SKU collision mid-batch: savepoint rolled back partial rows cleanly, fall back row-by-row
                Set<String> inserted = new HashSet<>();
                for (NormalizedImportProduct item : batch) {
                    if (insertSingleInternal(jobId, actorUserId, item, now)) {
                        inserted.add(item.sku());
                    }
                }
                return inserted;
            }

            List<String> skus = batch.stream().map(NormalizedImportProduct::sku).toList();
            MapSqlParameterSource params = new MapSqlParameterSource("skus", skus);
            Map<String, Long> idBySku = new HashMap<>(skus.size());
            namedJdbc.query(
                    "SELECT id, sku FROM products WHERE sku IN (:skus)",
                    params,
                    (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                        idBySku.put(rs.getString("sku"), rs.getLong("id"));
                    }
            );

            List<String> insertedSkus = new ArrayList<>(idBySku.keySet());
            if (!insertedSkus.isEmpty()) {
                jdbc.batchUpdate(
                        "INSERT INTO import_job_committed_skus (job_id, sku, created_at) VALUES (?, ?, ?)",
                        insertedSkus,
                        insertedSkus.size(),
                        (PreparedStatement ps, String sku) -> {
                            ps.setString(1, jobId);
                            ps.setString(2, sku);
                            ps.setTimestamp(3, now);
                        }
                );
            }

            List<NormalizedImportProduct> withPositiveStock = batch.stream()
                    .filter(item -> item.stockQuantity() > 0 && idBySku.containsKey(item.sku()))
                    .toList();

            if (!withPositiveStock.isEmpty()) {
                jdbc.batchUpdate("""
                        INSERT INTO inventory_movements (
                            product_id, order_id, movement_type, quantity_change,
                            stock_before, stock_after, reference_code, note, created_by_user_id, created_at
                        ) VALUES (?, NULL, 'OPENING_BALANCE', ?, 0, ?, ?, ?, ?, ?)
                        """,
                        withPositiveStock,
                        withPositiveStock.size(),
                        (PreparedStatement ps, NormalizedImportProduct row) -> {
                            ps.setLong(1, idBySku.get(row.sku()));
                            ps.setInt(2, row.stockQuantity());
                            ps.setInt(3, row.stockQuantity());
                            ps.setString(4, importReferenceCode(jobId, row.sku()));
                            ps.setString(5, "Nhập danh mục CSV (job " + shortJobId(jobId) + ")");
                            ps.setObject(6, actorUserId);
                            ps.setTimestamp(7, now);
                        }
                );
            }
            return new HashSet<>(idBySku.keySet());
        });
    }

    @Override
    @Transactional
    public boolean insertSingleRowWithOpeningMovement(
            String jobId,
            Long actorUserId,
            NormalizedImportProduct item
    ) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                insertSingleInternal(jobId, actorUserId, item, Timestamp.from(Instant.now()))
        );
    }

    private boolean insertSingleInternal(
            String jobId,
            Long actorUserId,
            NormalizedImportProduct row,
            Timestamp now
    ) {
        try {
            jdbc.update("""
                    INSERT INTO products (
                        sku, name, description, price, stock_quantity, status, version, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?)
                    """,
                    row.sku(), row.name(), row.description(), row.price(),
                    row.stockQuantity(), row.status().name(), now, now
            );
        } catch (DataIntegrityViolationException dup) {
            return false;
        }
        Long productId = jdbc.queryForObject("SELECT id FROM products WHERE sku = ?", Long.class, row.sku());
        jdbc.update(
                "INSERT INTO import_job_committed_skus (job_id, sku, created_at) VALUES (?, ?, ?)",
                jobId, row.sku(), now
        );
        if (productId != null && row.stockQuantity() > 0) {
            jdbc.update("""
                    INSERT INTO inventory_movements (
                        product_id, order_id, movement_type, quantity_change,
                        stock_before, stock_after, reference_code, note, created_by_user_id, created_at
                    ) VALUES (?, NULL, 'OPENING_BALANCE', ?, 0, ?, ?, ?, ?, ?)
                    """,
                    productId,
                    row.stockQuantity(),
                    row.stockQuantity(),
                    importReferenceCode(jobId, row.sku()),
                    "Nhập danh mục CSV (job " + shortJobId(jobId) + ")",
                    actorUserId,
                    now
            );
        }
        return true;
    }

    public static String importReferenceCode(String jobId, String sku) {
        String prefix = "IMP-" + shortJobId(jobId) + "-";
        if (prefix.length() + sku.length() <= 78) {
            return prefix + sku;
        }
        try {
            String hash = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(sku.getBytes(StandardCharsets.UTF_8))
            ).substring(0, 24);
            return prefix + sku.substring(0, 20) + "-" + hash;
        } catch (Exception ex) {
            return prefix + sku.substring(0, 50);
        }
    }

    private static String shortJobId(String jobId) {
        if (jobId == null) {
            return "unknown";
        }
        String clean = jobId.replace("-", "");
        return clean.length() > 12 ? clean.substring(0, 12) : clean;
    }
}
