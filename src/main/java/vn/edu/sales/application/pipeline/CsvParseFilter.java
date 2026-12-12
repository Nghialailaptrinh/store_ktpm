package vn.edu.sales.application.pipeline;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Filter 1 (Parse): Streaming RFC-4180 CSV parser reading bounded row batches from an InputStream
 * without buffering the entire CSV file into JVM heap (Phase 3.4 Pipes and Filters).
 */
public final class CsvParseFilter implements Closeable {
    private static final List<String> REQUIRED_COLUMNS = List.of(
            "sku", "name", "description", "price", "stockquantity", "status"
    );

    private final BufferedReader reader;
    private int currentLineNumber = 0;
    private boolean headerVerified = false;
    private boolean eof = false;

    public CsvParseFilter(InputStream inputStream) {
        this.reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8), 32 * 1024);
    }

    public void verifyHeader() throws IOException {
        if (headerVerified) {
            return;
        }
        String line;
        while ((line = reader.readLine()) != null) {
            currentLineNumber++;
            if (currentLineNumber == 1 && line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
            if (line.trim().isEmpty()) {
                continue;
            }
            List<String> cols = parseCsvLine(line);
            if (cols.size() < 5) {
                throw new IllegalArgumentException(
                        "Header CSV không hợp lệ (cần tối thiểu sku,name,description,price,stockQuantity[,status])"
                );
            }
            for (int i = 0; i < 5; i++) {
                String actual = cols.get(i).trim().toLowerCase(Locale.ROOT);
                if (!REQUIRED_COLUMNS.get(i).equals(actual)) {
                    throw new IllegalArgumentException(
                            "Cột CSV thứ " + (i + 1) + " phải là '" + REQUIRED_COLUMNS.get(i) + "' nhưng nhận '" + cols.get(i) + "'"
                    );
                }
            }
            if (cols.size() >= 6 && !"status".equals(cols.get(5).trim().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Cột CSV thứ 6 phải là 'status' nhưng nhận '" + cols.get(5) + "'");
            }
            headerVerified = true;
            return;
        }
        throw new IllegalArgumentException("Tệp CSV rỗng hoặc thiếu dòng tiêu đề");
    }

    public List<RawCsvRow> readNextBatch(int batchSize) throws IOException {
        verifyHeader();
        if (eof) {
            return List.of();
        }
        int target = Math.max(1, batchSize);
        List<RawCsvRow> batch = new ArrayList<>(target);
        while (batch.size() < target) {
            String line = reader.readLine();
            if (line == null) {
                eof = true;
                break;
            }
            currentLineNumber++;
            if (line.trim().isEmpty()) {
                continue;
            }
            List<String> fields = parseCsvLine(line);
            batch.add(new RawCsvRow(
                    currentLineNumber,
                    fields.size(),
                    fieldAt(fields, 0),
                    fieldAt(fields, 1),
                    fieldAt(fields, 2),
                    fieldAt(fields, 3),
                    fieldAt(fields, 4),
                    fieldAt(fields, 5)
            ));
        }
        return batch;
    }

    public static List<String> parseCsvLine(String line) {
        List<String> fields = new ArrayList<>(8);
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        current.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    current.append(ch);
                }
            } else {
                if (ch == '"') {
                    inQuotes = true;
                } else if (ch == ',') {
                    fields.add(current.toString());
                    current.setLength(0);
                } else {
                    current.append(ch);
                }
            }
        }
        fields.add(current.toString());
        return fields;
    }

    private static String fieldAt(List<String> fields, int idx) {
        return idx < fields.size() ? fields.get(idx) : "";
    }

    @Override
    public void close() throws IOException {
        reader.close();
    }

    public record RawCsvRow(
            int lineNumber,
            int columnCount,
            String sku,
            String name,
            String description,
            String price,
            String stockQuantity,
            String status
    ) {}
}
