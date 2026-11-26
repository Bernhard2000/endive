package run.endive.compiler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Execution profile captured from Endive-instrumented runs, keyed by Wasm function id and {@code
 * SplitterCfg} basic-block and edge indices.
 */
public final class ExecutionProfile {

    public static final int FORMAT_VERSION = 1;

    private final String moduleDigest;
    private final Map<Integer, FunctionProfile> functions;

    public ExecutionProfile(String moduleDigest, Map<Integer, FunctionProfile> functions) {
        this.moduleDigest = moduleDigest;
        this.functions = Collections.unmodifiableMap(new LinkedHashMap<>(functions));
    }

    public String moduleDigest() {
        return moduleDigest;
    }

    public Map<Integer, FunctionProfile> functions() {
        return functions;
    }

    public FunctionProfile function(int funcId) {
        return functions.get(funcId);
    }

    /** Short fingerprint suitable for cache keys. */
    public String fingerprint() {
        long h = 1469598103934665603L;
        if (moduleDigest != null) {
            for (int i = 0; i < moduleDigest.length(); i++) {
                h ^= moduleDigest.charAt(i);
                h *= 1099511628211L;
            }
        }
        for (var entry : functions.entrySet()) {
            h ^= entry.getKey();
            h *= 1099511628211L;
            var fp = entry.getValue();
            h ^= fp.instructionCount();
            h *= 1099511628211L;
            h ^= fp.entryCount();
            h *= 1099511628211L;
            for (long c : fp.blockCounts) {
                h ^= c;
                h *= 1099511628211L;
            }
            for (long c : fp.edgeCounts) {
                h ^= c;
                h *= 1099511628211L;
            }
        }
        return Long.toHexString(h);
    }

    /** Merges multiple compatible profiles by summing counts; fails closed on shape mismatch. */
    public static ExecutionProfile merge(List<ExecutionProfile> profiles) {
        if (profiles == null || profiles.isEmpty()) {
            throw new IllegalArgumentException("At least one profile is required to merge");
        }
        String digest = profiles.get(0).moduleDigest;
        Map<Integer, FunctionProfile> merged = new LinkedHashMap<>();
        for (var p : profiles) {
            if (digest != null && p.moduleDigest != null && !digest.equals(p.moduleDigest)) {
                throw new IllegalArgumentException(
                        "Cannot merge profiles with different module digests: "
                                + digest
                                + " vs "
                                + p.moduleDigest);
            }
            if (digest == null) {
                digest = p.moduleDigest;
            }
            for (var entry : p.functions.entrySet()) {
                int funcId = entry.getKey();
                var fp = entry.getValue();
                var cur = merged.get(funcId);
                if (cur == null) {
                    merged.put(funcId, fp.copy());
                } else {
                    cur.addFrom(fp);
                }
            }
        }
        return new ExecutionProfile(digest, merged);
    }

    public void save(Path path) throws IOException {
        Files.writeString(path, toJson(), StandardCharsets.UTF_8);
    }

    public static ExecutionProfile load(Path path) throws IOException {
        return fromJson(Files.readString(path, StandardCharsets.UTF_8));
    }

    public String toJson() {
        var sb = new StringBuilder(4096);
        sb.append("{\n  \"version\": ").append(FORMAT_VERSION);
        sb.append(",\n  \"moduleDigest\": ");
        if (moduleDigest == null) {
            sb.append("null");
        } else {
            appendJsonString(sb, moduleDigest);
        }
        sb.append(",\n  \"functions\": {\n");
        int fi = 0;
        for (var entry : functions.entrySet()) {
            if (fi++ > 0) {
                sb.append(",\n");
            }
            var fp = entry.getValue();
            sb.append("    \"").append(entry.getKey()).append("\": {");
            sb.append("\"instructionCount\": ").append(fp.instructionCount);
            sb.append(", \"entryCount\": ").append(fp.entryCount);
            sb.append(", \"blockStarts\": ");
            appendIntArray(sb, fp.blockStarts);
            sb.append(", \"blockCounts\": ");
            appendLongArray(sb, fp.blockCounts);
            sb.append(", \"edgeFrom\": ");
            appendIntArray(sb, fp.edgeFrom);
            sb.append(", \"edgeTo\": ");
            appendIntArray(sb, fp.edgeTo);
            sb.append(", \"edgeCounts\": ");
            appendLongArray(sb, fp.edgeCounts);
            sb.append("}");
        }
        sb.append("\n  }\n}\n");
        return sb.toString();
    }

    public static ExecutionProfile fromJson(String json) {
        var parser = new JsonParser(json);
        Map<String, Object> root = parser.parseObject();
        int version = toInt(root.get("version"));
        if (version != FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported profile version: " + version);
        }
        String digest = (String) root.get("moduleDigest");
        @SuppressWarnings("unchecked")
        Map<String, Object> funcsObj = (Map<String, Object>) root.get("functions");
        Map<Integer, FunctionProfile> functions = new LinkedHashMap<>();
        if (funcsObj != null) {
            for (var entry : funcsObj.entrySet()) {
                int funcId = Integer.parseInt(entry.getKey());
                @SuppressWarnings("unchecked")
                Map<String, Object> f = (Map<String, Object>) entry.getValue();
                int insCount = toInt(f.get("instructionCount"));
                long entryCount =
                        f.get("entryCount") != null
                                ? ((Number) f.get("entryCount")).longValue()
                                : 0L;
                int[] blockStarts = toIntArray(f.get("blockStarts"));
                long[] blockCounts = toLongArray(f.get("blockCounts"));
                int[] edgeFrom = toIntArray(f.get("edgeFrom"));
                int[] edgeTo = toIntArray(f.get("edgeTo"));
                long[] edgeCounts = toLongArray(f.get("edgeCounts"));
                functions.put(
                        funcId,
                        new FunctionProfile(
                                funcId,
                                insCount,
                                entryCount,
                                blockStarts,
                                blockCounts,
                                edgeFrom,
                                edgeTo,
                                edgeCounts));
            }
        }
        return new ExecutionProfile(digest, functions);
    }

    /** Per-function entry, block, and edge execution counts. */
    public static final class FunctionProfile {
        private final int funcId;
        private final int instructionCount;
        private long entryCount;
        private final int[] blockStarts;
        private final long[] blockCounts;
        private final int[] edgeFrom;
        private final int[] edgeTo;
        private final long[] edgeCounts;

        public FunctionProfile(
                int funcId,
                int instructionCount,
                long entryCount,
                int[] blockStarts,
                long[] blockCounts,
                int[] edgeFrom,
                int[] edgeTo,
                long[] edgeCounts) {
            if (blockStarts.length != blockCounts.length) {
                throw new IllegalArgumentException("blockStarts/blockCounts length mismatch");
            }
            if (edgeFrom.length != edgeTo.length || edgeFrom.length != edgeCounts.length) {
                throw new IllegalArgumentException("edge arrays length mismatch");
            }
            this.funcId = funcId;
            this.instructionCount = instructionCount;
            this.entryCount = entryCount;
            this.blockStarts = blockStarts.clone();
            this.blockCounts = blockCounts.clone();
            this.edgeFrom = edgeFrom.clone();
            this.edgeTo = edgeTo.clone();
            this.edgeCounts = edgeCounts.clone();
        }

        public int funcId() {
            return funcId;
        }

        public int instructionCount() {
            return instructionCount;
        }

        public int blockCountLength() {
            return blockCounts.length;
        }

        public int[] blockStarts() {
            return blockStarts.clone();
        }

        public long entryCount() {
            return entryCount;
        }

        public long blockCount(int blockId) {
            return (blockId >= 0 && blockId < blockCounts.length) ? blockCounts[blockId] : 0L;
        }

        public long hottestBlockCount() {
            long max = 0L;
            for (long c : blockCounts) {
                if (c > max) {
                    max = c;
                }
            }
            return max;
        }

        public long edgeCount(int fromBlock, int toBlock) {
            for (int i = 0; i < edgeFrom.length; i++) {
                if (edgeFrom[i] == fromBlock && edgeTo[i] == toBlock) {
                    return edgeCounts[i];
                }
            }
            return 0L;
        }

        public int edgeCountLength() {
            return edgeCounts.length;
        }

        public int edgeFrom(int index) {
            return edgeFrom[index];
        }

        public int edgeTo(int index) {
            return edgeTo[index];
        }

        public long edgeCountAt(int index) {
            return edgeCounts[index];
        }

        public boolean matchesShape(int expectedInstructionCount, int[] expectedBlockStarts) {
            return this.instructionCount == expectedInstructionCount
                    && Arrays.equals(this.blockStarts, expectedBlockStarts);
        }

        FunctionProfile copy() {
            return new FunctionProfile(
                    funcId,
                    instructionCount,
                    entryCount,
                    blockStarts,
                    blockCounts,
                    edgeFrom,
                    edgeTo,
                    edgeCounts);
        }

        void addFrom(FunctionProfile other) {
            if (!matchesShape(other.instructionCount, other.blockStarts)
                    || !Arrays.equals(edgeFrom, other.edgeFrom)
                    || !Arrays.equals(edgeTo, other.edgeTo)) {
                throw new IllegalArgumentException(
                        "Function profile shape mismatch for funcId " + funcId);
            }
            this.entryCount += other.entryCount;
            for (int i = 0; i < blockCounts.length; i++) {
                blockCounts[i] += other.blockCounts[i];
            }
            for (int i = 0; i < edgeCounts.length; i++) {
                edgeCounts[i] += other.edgeCounts[i];
            }
        }
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\t') {
                sb.append("\\t");
            } else {
                sb.append(c);
            }
        }
        sb.append('"');
    }

    private static void appendIntArray(StringBuilder sb, int[] arr) {
        sb.append('[');
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(arr[i]);
        }
        sb.append(']');
    }

    private static void appendLongArray(StringBuilder sb, long[] arr) {
        sb.append('[');
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(arr[i]);
        }
        sb.append(']');
    }

    private static int toInt(Object o) {
        return ((Number) Objects.requireNonNull(o)).intValue();
    }

    @SuppressWarnings("unchecked")
    private static int[] toIntArray(Object o) {
        var list = (List<Object>) o;
        if (list == null) {
            return new int[0];
        }
        int[] arr = new int[list.size()];
        for (int i = 0; i < list.size(); i++) {
            arr[i] = ((Number) list.get(i)).intValue();
        }
        return arr;
    }

    @SuppressWarnings("unchecked")
    private static long[] toLongArray(Object o) {
        var list = (List<Object>) o;
        if (list == null) {
            return new long[0];
        }
        long[] arr = new long[list.size()];
        for (int i = 0; i < list.size(); i++) {
            arr[i] = ((Number) list.get(i)).longValue();
        }
        return arr;
    }

    private static final class JsonParser {
        private final String s;
        private int pos;

        JsonParser(String s) {
            this.s = s;
        }

        Map<String, Object> parseObject() {
            skipWs();
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = parseString();
                skipWs();
                expect(':');
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                if (peek(',')) {
                    pos++;
                } else if (peek('}')) {
                    pos++;
                    return map;
                } else {
                    throw new IllegalArgumentException("Expected ',' or '}' at " + pos);
                }
            }
        }

        private Object parseValue() {
            skipWs();
            if (pos >= s.length()) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            char c = s.charAt(pos);
            if (c == '{') {
                return parseObject();
            }
            if (c == '[') {
                return parseArray();
            }
            if (c == '"') {
                return parseString();
            }
            if (c == 'n') {
                expectLiteral("null");
                return null;
            }
            if (c == 't') {
                expectLiteral("true");
                return true;
            }
            if (c == 'f') {
                expectLiteral("false");
                return false;
            }
            return parseNumber();
        }

        private List<Object> parseArray() {
            expect('[');
            List<Object> list = new java.util.ArrayList<>();
            skipWs();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (peek(',')) {
                    pos++;
                } else if (peek(']')) {
                    pos++;
                    return list;
                } else {
                    throw new IllegalArgumentException("Expected ',' or ']' at " + pos);
                }
            }
        }

        private String parseString() {
            expect('"');
            var sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"':
                        case '\\':
                        case '/':
                            sb.append(esc);
                            break;
                        case 'n':
                            sb.append('\n');
                            break;
                        case 'r':
                            sb.append('\r');
                            break;
                        case 't':
                            sb.append('\t');
                            break;
                        default:
                            sb.append(esc);
                            break;
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private Long parseNumber() {
            int start = pos;
            if (s.charAt(pos) == '-') {
                pos++;
            }
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                pos++;
            }
            return Long.parseLong(s.substring(start, pos));
        }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }

        private boolean peek(char c) {
            return pos < s.length() && s.charAt(pos) == c;
        }

        private void expect(char c) {
            if (pos >= s.length() || s.charAt(pos) != c) {
                throw new IllegalArgumentException("Expected '" + c + "' at " + pos);
            }
            pos++;
        }

        private void expectLiteral(String lit) {
            if (!s.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Expected '" + lit + "' at " + pos);
            }
            pos += lit.length();
        }
    }
}
