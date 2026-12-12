package vn.edu.sales.infrastructure.integration;

import com.fasterxml.jackson.databind.JsonNode;
import vn.edu.sales.application.port.out.LegacyOrderGatewayPort;
import vn.edu.sales.domain.model.LegacyOrderSnapshot;
import vn.edu.sales.domain.model.OrderStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Anti-Corruption Layer (ACL) translating Legacy Shop Vietnamese PascalCase contract
 * (`MaDon`, `KhachHang.HoTen`, `KhachHang.DienThoai`, `TongTien`, `TrangThai`) into Store domain
 * {@link LegacyOrderSnapshot} without leaking legacy field names or status strings into Domain.
 */
public class LegacyOrderAclAdapter implements LegacyOrderGatewayPort {
    private final ProviderHttpTransport transport;
    private final ProviderResilienceCoordinator resilience;

    public LegacyOrderAclAdapter(ProviderHttpTransport transport, ProviderResilienceCoordinator resilience) {
        this.transport = transport;
        this.resilience = resilience;
    }

    @Override
    public Optional<LegacyOrderSnapshot> fetchLegacyOrder(String legacyOrderCode) {
        try {
            JsonNode resp = resilience.execute(
                    ProviderResilienceCoordinator.LEGACY,
                    true,
                    applyTimeout -> transport.getJson(
                            "/ext/legacy-shop/v1/orders/" + legacyOrderCode,
                            Map.of(),
                            applyTimeout
                    )
            );
            return Optional.of(translateLegacyOrder(resp));
        } catch (ProviderClientException clientEx) {
            if (clientEx.httpStatus() == 404) {
                return Optional.empty();
            }
            throw new IllegalArgumentException("Lỗi dữ liệu từ hệ thống cũ: " + clientEx.getMessage());
        }
    }

    public static LegacyOrderSnapshot translateLegacyOrder(JsonNode resp) {
        String maDon = resp.path("MaDon").asText("").trim();
        if (maDon.isEmpty()) {
            throw new IllegalArgumentException("ACL từ chối bản ghi Legacy thiếu MaDon");
        }
        JsonNode kh = resp.path("KhachHang");
        String hoTen = kh.isObject() ? kh.path("HoTen").asText("").trim() : resp.path("KhachHang").asText("").trim();
        if (hoTen.isEmpty()) {
            throw new IllegalArgumentException("ACL từ chối bản ghi Legacy thiếu tên KhachHang");
        }
        String dienThoai = kh.isObject() ? kh.path("DienThoai").asText("").trim() : "";

        BigDecimal tongTien;
        try {
            tongTien = new BigDecimal(resp.path("TongTien").asText("").trim()).setScale(2, RoundingMode.HALF_UP);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("ACL từ chối TongTien không hợp lệ trên bản ghi Legacy");
        }
        if (tongTien.signum() < 0) {
            throw new IllegalArgumentException("ACL từ chối TongTien âm trên bản ghi Legacy");
        }

        OrderStatus mappedStatus = mapLegacyStatus(resp.path("TrangThai").asText(""));
        String sourceSys = resp.path("NguonHeThong").asText("LEGACY_SHOP_V1").trim();
        return new LegacyOrderSnapshot(
                sourceSys.isEmpty() ? "LEGACY_SHOP_V1" : sourceSys,
                maDon,
                hoTen,
                dienThoai,
                tongTien,
                mappedStatus,
                Instant.now()
        );
    }

    public static OrderStatus mapLegacyStatus(String trangThai) {
        if (trangThai == null || trangThai.isBlank()) {
            throw new IllegalArgumentException("ACL từ chối TrangThai rỗng từ hệ thống cũ");
        }
        return switch (trangThai.trim().toUpperCase(Locale.ROOT)) {
            case "CHO_XU_LY" -> OrderStatus.PENDING;
            case "DA_XAC_NHAN" -> OrderStatus.CONFIRMED;
            case "DANG_GIAO" -> OrderStatus.SHIPPING;
            case "HOAN_TAT" -> OrderStatus.COMPLETED;
            case "DA_HUY" -> OrderStatus.CANCELLED;
            default -> throw new IllegalArgumentException("ACL từ chối TrangThai không xác định: " + trangThai);
        };
    }
}
