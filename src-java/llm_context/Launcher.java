package llm_context;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** JVM entry point with pure-Java global daemon fast path before loading Clojure. */
public final class Launcher {
    private static final long FAST_PATH_TIMEOUT_MS = 30_000L;

    private Launcher() {}

    public static void main(String[] args) {
        Integer exitCode = tryCliFastPath(args);
        if (exitCode != null) {
            System.exit(exitCode);
        }
        String[] clojureArgs = new String[args.length + 2];
        clojureArgs[0] = "-m";
        clojureArgs[1] = "llm-context.main";
        System.arraycopy(args, 0, clojureArgs, 2, args.length);
        clojure.main.main(clojureArgs);
    }

    private static final class FastPathTimeoutException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static Integer tryCliFastPath(String[] args) {
        try {
            if ("1".equals(System.getenv("LLM_CONTEXT_NO_FAST_PATH"))) {
                return null;
            }
            String mode = System.getenv("LLM_CONTEXT_MODE");
            if (mode != null && "local".equals(mode.trim().toLowerCase(Locale.ROOT))) {
                return null;
            }
            if (!isFastPathAllowed(args)) {
                return null;
            }

            Path descPath = resolveRuntimeDir().resolve("service.edn");
            if (!Files.isRegularFile(descPath)) {
                return null;
            }
            String text = Files.readString(descPath, StandardCharsets.UTF_8);

            boolean isUnix = Pattern.compile(":transport\\s+:unix\\b").matcher(text).find();
            boolean isTcp = !isUnix && Pattern.compile(":transport\\s+:tcp\\b").matcher(text).find();
            if (!isUnix && !isTcp) {
                return null;
            }

            Long pv = extractLong(text, ":protocol-version");
            Long startedAt = extractLong(text, ":started-at");
            Long pid = extractLong(text, ":pid");
            Long remoteJarMtime = extractLong(text, ":jar-mtime");
            String token = extractString(text, ":token");
            if (pv == null || startedAt == null || pid == null || token == null || pv != 2L) {
                return null;
            }

            Long localJarMtime = resolveOwnJarMtime();
            if (localJarMtime != null) {
                if (remoteJarMtime != null && !remoteJarMtime.equals(localJarMtime)) {
                    return null;
                }
                if (localJarMtime > startedAt) {
                    return null;
                }
            }

            String dataEnv = nonBlank(System.getenv("LLM_CONTEXT_DATA_DIR"));
            if (dataEnv != null) {
                String descDataDir = extractString(text, ":data-dir");
                if (descDataDir == null
                        || !Paths.get(descDataDir).toAbsolutePath().normalize()
                                .equals(Paths.get(dataEnv).toAbsolutePath().normalize())) {
                    return null;
                }
            }

            if (!ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) {
                return null;
            }

            StandardProtocolFamily family;
            SocketAddress address;
            if (isUnix) {
                String sockPath = extractString(text, "(?::socket-path|:socket)");
                if (sockPath == null) {
                    return null;
                }
                family = StandardProtocolFamily.UNIX;
                address = UnixDomainSocketAddress.of(sockPath);
            } else {
                String host = extractString(text, ":host");
                if (host == null) {
                    host = "127.0.0.1";
                }
                Long port = extractLong(text, ":port");
                if (port == null) {
                    return null;
                }
                family = StandardProtocolFamily.INET;
                address = new InetSocketAddress(host, port.intValue());
            }

            StringBuilder payload = new StringBuilder();
            payload.append("{:op :cli-fast :protocol-version 2 :token ");
            appendJsonString(payload, token);
            payload.append(" :cwd ");
            appendJsonString(payload, Path.of("").toAbsolutePath().normalize().toString());
            payload.append(" :args [");
            for (int i = 0; i < args.length; i++) {
                if (i > 0) {
                    payload.append(' ');
                }
                appendJsonString(payload, args[i]);
            }
            payload.append("]}\n");

            String responseLine = sendRequest(family, address, payload.toString().getBytes(StandardCharsets.UTF_8));
            Map<String, Object> resp = parseJsonObject(responseLine);
            if (resp == null || Boolean.TRUE.equals(resp.get("fallback")) || !(resp.get("exit-code") instanceof Number)) {
                return null;
            }

            Object outObj = resp.get("stdout");
            if (outObj instanceof String out && !out.isEmpty()) {
                System.out.print(out);
                System.out.flush();
            }
            Object errObj = resp.get("stderr");
            Object errorObj = resp.get("error");
            if (errObj instanceof String err && !err.isEmpty()) {
                System.err.print(err);
                System.err.flush();
            } else if (errorObj != null) {
                System.err.println(String.valueOf(errorObj));
                System.err.flush();
            }
            return ((Number) resp.get("exit-code")).intValue();
        } catch (FastPathTimeoutException e) {
            System.err.println("Global daemon request timed out after 30000 ms");
            System.err.flush();
            return 1;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isFastPathAllowed(String[] args) {
        int i = 0;
        boolean localFlag = false;
        boolean helpFlag = false;
        String cmd = null;
        List<String> cmdArgs = new ArrayList<>();
        while (i < args.length) {
            String a = args[i];
            if ("-C".equals(a) || "--project".equals(a)) {
                if (i + 1 >= args.length) return false;
                i += 2;
            } else if ("--local".equals(a)) {
                localFlag = true;
                i += 1;
            } else if ("--global".equals(a) || "--no-autostart".equals(a) || "-q".equals(a) || "--quiet".equals(a)) {
                i += 1;
            } else if ("--repo-id".equals(a)) {
                if (i + 1 >= args.length) return false;
                i += 2;
            } else if ("-h".equals(a) || "--help".equals(a)) {
                helpFlag = true;
                i += 1;
            } else if (cmd == null) {
                cmd = a;
                i += 1;
            } else {
                cmdArgs.add(a);
                i += 1;
            }
        }
        if (localFlag) {
            return false;
        }
        String effCmd = (helpFlag || cmd == null) ? "help" : cmd;
        String subcmd = cmdArgs.isEmpty() ? null : cmdArgs.get(0);
        return switch (effCmd) {
            case "help", "version", "query", "context", "stats", "entry-points", "side-effects" -> true;
            case "export", "summary" -> cmdArgs.stream()
                    .noneMatch(x -> "--output".equals(x) || "-o".equals(x) || x.startsWith("--output="));
            case "semantic" -> (subcmd == null || "status".equals(subcmd)
                    || "failures".equals(subcmd) || "dirty".equals(subcmd))
                    && !cmdArgs.contains("--watch");
            case "service" -> subcmd == null || "status".equals(subcmd);
            default -> false;
        };
    }

    private static String nonBlank(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static Path resolveRuntimeDir() {
        String rtEnv = nonBlank(System.getenv("LLM_CONTEXT_RUNTIME_DIR"));
        if (rtEnv != null) {
            return Paths.get(rtEnv).toAbsolutePath().normalize();
        }
        String xdgRt = nonBlank(System.getenv("XDG_RUNTIME_DIR"));
        if (xdgRt != null) {
            return Paths.get(xdgRt).toAbsolutePath().normalize().resolve("llm-context");
        }
        boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        if (isWindows) {
            String localAppData = nonBlank(System.getenv("LOCALAPPDATA"));
            String base = localAppData != null ? localAppData : System.getProperty("user.home");
            return Paths.get(base).toAbsolutePath().normalize().resolve("llm-context").resolve("state");
        }
        return Paths.get(System.getProperty("user.home")).toAbsolutePath().normalize()
                .resolve(".local").resolve("state").resolve("llm-context");
    }

    private static Long resolveOwnJarMtime() {
        try {
            CodeSource cs = Launcher.class.getProtectionDomain().getCodeSource();
            if (cs == null) return null;
            URL loc = cs.getLocation();
            if (loc == null) return null;
            Path path = Paths.get(loc.toURI());
            if (Files.isRegularFile(path) && path.getFileName().toString().endsWith(".jar")) {
                return Files.getLastModifiedTime(path).toMillis();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Long extractLong(String text, String keyRegex) {
        Matcher m = Pattern.compile(keyRegex + "\\s+(\\d+)").matcher(text);
        return m.find() ? Long.parseLong(m.group(1)) : null;
    }

    private static String extractString(String text, String keyRegex) {
        Matcher m = Pattern.compile(keyRegex + "\\s+\"([^\"\\\\]*(?:\\\\.[^\"\\\\]*)*)\"").matcher(text);
        if (!m.find()) {
            return null;
        }
        return unescapeString(m.group(1));
    }

    private static String unescapeString(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 1 < raw.length()) {
                char next = raw.charAt(++i);
                switch (next) {
                    case '"', '\\', '/' -> sb.append(next);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (i + 4 < raw.length()) {
                            sb.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
                            i += 4;
                        }
                    }
                    default -> sb.append(next);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static String sendRequest(StandardProtocolFamily family, SocketAddress address, byte[] payload)
            throws IOException {
        long deadlineNanos = System.nanoTime() + FAST_PATH_TIMEOUT_MS * 1_000_000L;
        try (SocketChannel channel = SocketChannel.open(family);
             Selector selector = Selector.open()) {
            channel.configureBlocking(false);
            if (!channel.connect(address)) {
                SelectionKey key = channel.register(selector, SelectionKey.OP_CONNECT);
                while (!channel.finishConnect()) {
                    awaitReady(selector, deadlineNanos);
                    if (key.isConnectable() && channel.finishConnect()) {
                        break;
                    }
                }
            }

            ByteBuffer writeBuf = ByteBuffer.wrap(payload);
            while (writeBuf.hasRemaining()) {
                int wrote = channel.write(writeBuf);
                if (wrote == 0 && writeBuf.hasRemaining()) {
                    channel.register(selector, SelectionKey.OP_WRITE);
                    awaitReady(selector, deadlineNanos);
                }
            }

            channel.register(selector, SelectionKey.OP_READ);
            ByteBuffer readBuf = ByteBuffer.allocate(65536);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            while (true) {
                readBuf.clear();
                int n = channel.read(readBuf);
                if (n > 0) {
                    byte[] arr = readBuf.array();
                    for (int i = 0; i < n; i++) {
                        if (arr[i] == '\n') {
                            out.write(arr, 0, i);
                            return out.toString(StandardCharsets.UTF_8);
                        }
                    }
                    out.write(arr, 0, n);
                } else if (n < 0) {
                    return out.toString(StandardCharsets.UTF_8);
                } else {
                    awaitReady(selector, deadlineNanos);
                }
            }
        }
    }

    private static void awaitReady(Selector selector, long deadlineNanos) throws IOException {
        long remMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
        if (remMs <= 0) {
            throw new FastPathTimeoutException();
        }
        int selected = selector.select(remMs);
        if (selected == 0 && System.nanoTime() >= deadlineNanos) {
            throw new FastPathTimeoutException();
        }
        selector.selectedKeys().clear();
    }

    private static Map<String, Object> parseJsonObject(String json) {
        if (json == null) return null;
        JsonParser p = new JsonParser(json);
        Object val = p.parseValue();
        if (val instanceof Map<?, ?>) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) val;
            return map;
        }
        return null;
    }

    private static final class JsonParser {
        private final String s;
        private int pos;

        JsonParser(String s) {
            this.s = s;
        }

        Object parseValue() {
            skipWs();
            if (pos >= s.length()) return null;
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> consumeLiteral("true", Boolean.TRUE);
                case 'f' -> consumeLiteral("false", Boolean.FALSE);
                case 'n' -> consumeLiteral("null", null);
                default -> parseNumber();
            };
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new HashMap<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (pos < s.length()) {
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != '"') throw new IllegalArgumentException();
                String key = parseString();
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != ':') throw new IllegalArgumentException();
                pos++;
                map.put(key, parseValue());
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ',') {
                    pos++;
                } else if (pos < s.length() && s.charAt(pos) == '}') {
                    pos++;
                    return map;
                } else {
                    throw new IllegalArgumentException();
                }
            }
            throw new IllegalArgumentException();
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (pos < s.length()) {
                list.add(parseValue());
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ',') {
                    pos++;
                } else if (pos < s.length() && s.charAt(pos) == ']') {
                    pos++;
                    return list;
                } else {
                    throw new IllegalArgumentException();
                }
            }
            throw new IllegalArgumentException();
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= s.length()) throw new IllegalArgumentException();
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > s.length()) throw new IllegalArgumentException();
                            sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException();
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException();
        }

        private Object consumeLiteral(String lit, Object val) {
            if (!s.startsWith(lit, pos)) throw new IllegalArgumentException();
            pos += lit.length();
            return val;
        }

        private Number parseNumber() {
            int start = pos;
            if (s.charAt(pos) == '-') pos++;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            boolean isFloat = false;
            if (pos < s.length() && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            }
            String num = s.substring(start, pos);
            return isFloat ? Double.parseDouble(num) : Long.parseLong(num);
        }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }
    }
}
