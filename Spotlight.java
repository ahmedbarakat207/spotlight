import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.*;
import java.io.*;
import java.math.*;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.regex.*;
import javax.swing.*;
import javax.swing.event.*;
import javax.swing.table.*;

public class Spotlight implements KeyListener, MouseListener, DocumentListener {
    static final String OS = System.getProperty("os.name").toLowerCase(Locale.ROOT);
    static final boolean WINDOWS = OS.startsWith("windows"), MAC = OS.startsWith("mac");
    static final String HOME = System.getProperty("user.home");
    static final char SEP = File.separatorChar;
    static final String BOUNDARIES = " ._-" + SEP;

    static final int MAX_RESULTS = 60, VISIBLE_ROWS = 9, CANDIDATE_CAP = 20_000;
    static final int MIN_FUZZY_CHARS = 3, GRAM = 3, SHORT_TOP_K = 60, SHORT_HEAP_SIZE = 90;
    static final boolean FUZZY_FALLBACK = true;
    static final int DEBOUNCE_MS = 25, SLOW_LOOKUP_MS = 450, REINDEX_MS = 15 * 60 * 1000;
    static final int THREADS = Math.min(16, Runtime.getRuntime().availableProcessors() * 2);
    static final int WIDTH = 780, MAX_MATH_CHARS = 200, MAX_EXPONENT = 10_000, MAX_FACTORIAL = 500;
    static final int MAX_BITS = 100_000, ANSWER_MAX_CHARS = 400;
    static final Duration WEB_TIMEOUT = Duration.ofSeconds(6);
    static final String USER_AGENT = "pyspotlight/1.0 (local desktop launcher)";

    static final Set<String> IGNORED_NAMES = Set.of(".git", ".svn", ".hg", ".cache", ".trash", ".npm",
        ".venv", "venv", "node_modules", "__pycache__", "site-packages", "appdata", "$recycle.bin",
        "system volume information", "windows.old");
    static final Set<String> IGNORED_PATHS = ignoredPaths();

    static String normCase(String p) { return WINDOWS ? p.toLowerCase(Locale.ROOT) : p; }

    static Set<String> ignoredPaths() {
        List<String> raw;
        if (WINDOWS) raw = List.of(Objects.requireNonNullElse(System.getenv("SystemRoot"), "C:\\Windows"));
        else if (MAC) raw = List.of("/System/Library", "/System/Volumes", "/Volumes", "/dev", "/cores",
                "/private/var", HOME + "/Library");
        else raw = List.of("/proc", "/sys", "/dev", "/run", "/snap", "/var/lib", "/var/cache");
        Set<String> out = new HashSet<>();
        for (String p : raw) out.add(normCase(p));
        return out;
    }

    static Path cacheDir() throws IOException {
        Path base;
        if (WINDOWS) base = Path.of(Objects.requireNonNullElse(System.getenv("LOCALAPPDATA"), HOME));
        else if (MAC) base = Path.of(HOME, "Library", "Caches");
        else base = Path.of(Objects.requireNonNullElse(System.getenv("XDG_CACHE_HOME"), HOME + "/.cache"));
        return Files.createDirectories(base.resolve("pyspotlight"));
    }

    static List<String> defaultRoots() {
        List<String> roots = new ArrayList<>(List.of(HOME));
        if (WINDOWS) for (File drive : File.listRoots()) roots.add(drive.getPath());
        else roots.add("/");
        return roots;
    }

    static void runDetached(String... command) throws IOException {
        new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    static void openItem(String path) throws IOException {
        if (WINDOWS) Desktop.getDesktop().open(new File(path));
        else runDetached(MAC ? "open" : "xdg-open", path);
    }

    static void reveal(String path) throws IOException {
        if (WINDOWS) runDetached("explorer", "/select,", path);
        else if (MAC) runDetached("open", "-R", path);
        else runDetached("xdg-open", Objects.requireNonNullElse(new File(path).getParent(), path));
    }

    static String shortenHome(String path) {
        if (path.equals(HOME)) return "~";
        return path.startsWith(HOME + SEP) ? "~" + path.substring(HOME.length()) : path;
    }

    static String kindLabel(String path, boolean dir) {
        if (path.toLowerCase(Locale.ROOT).endsWith(".app")) return "Application";
        if (dir) return "Folder";
        String name = path.substring(path.lastIndexOf(SEP) + 1);
        int dot = name.lastIndexOf('.');
        return dot > 0 && dot < name.length() - 1 ? name.substring(dot + 1).toUpperCase(Locale.ROOT) : "File";
    }

    static void crawl(List<String> roots, List<String[]> entries) throws InterruptedException {
        Set<String> rootKeys = new HashSet<>();
        List<Path> starts = new ArrayList<>();
        for (String r : roots) {
            Path p = Path.of(r).normalize();
            if (rootKeys.add(normCase(p.toString()))) starts.add(p);
        }
        ExecutorService pool = Executors.newFixedThreadPool(THREADS, r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        Phaser pending = new Phaser(1);
        for (Path p : starts) submitDir(pool, pending, p, rootKeys, entries);
        pending.arriveAndAwaitAdvance();
        pool.shutdown();
    }

    static void submitDir(ExecutorService pool, Phaser pending, Path dir, Set<String> rootKeys, List<String[]> entries) {
        Runnable task = () -> scan(pool, pending, dir, rootKeys, entries);
        if (pending.getRegisteredParties() > 60_000) { task.run(); return; }
        pending.register();
        pool.execute(() -> {
            try { task.run(); } finally { pending.arriveAndDeregister(); }
        });
    }

    static void scan(ExecutorService pool, Phaser pending, Path dir, Set<String> rootKeys, List<String[]> entries) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path item : stream) {
                String name = item.getFileName().toString();
                if (name.startsWith(".")) continue;
                BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(item, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (IOException e) { continue; }
                String full = item.toString();
                entries.add(entry(full, attrs.isDirectory()));
                String key = normCase(full);
                if (attrs.isDirectory() && !(WINDOWS && attrs.isOther())
                        && !IGNORED_NAMES.contains(name.toLowerCase(Locale.ROOT))
                        && !rootKeys.contains(key) && !IGNORED_PATHS.contains(key)) {
                    submitDir(pool, pending, item, rootKeys, entries);
                }
            }
        } catch (IOException | DirectoryIteratorException | SecurityException ignored) {
        }
    }

    static List<String[]> loadIndex(Path file) {
        List<String[]> out = new ArrayList<>();
        if (!Files.exists(file)) return out;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            int n = in.readInt();
            for (int i = 0; i < n; i++) out.add(entry(in.readUTF(), in.readBoolean()));
        } catch (IOException e) {
            file.toFile().delete();
            out.clear();
        }
        return out;
    }

    static void saveIndex(Path file, List<String[]> entries) {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                out.writeInt(entries.size());
                for (String[] e : entries) {
                    out.writeUTF(e[0]);
                    out.writeBoolean(isDir(e));
                }
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
        }
    }

    static String[] entry(String path, boolean dir) {
        return new String[] {path, path.toLowerCase(Locale.ROOT), dir ? "d" : ""};
    }

    static boolean isDir(String[] e) { return !e[2].isEmpty(); }

    static String nameOf(String[] e) { return e[1].substring(e[1].lastIndexOf(SEP) + 1); }

    static Map<String, Object> parseQuery(String raw) {
        List<String> tokens = new ArrayList<>();
        Map<String, Object> q = new HashMap<>();
        for (String word : raw.toLowerCase(Locale.ROOT).trim().split("\\s+")) {
            if (word.isEmpty()) continue;
            if (word.startsWith("ext:") && word.length() > 4) q.put("ext", "." + word.substring(4).replaceFirst("^\\.+", ""));
            else if (word.equals("kind:folder") || word.equals("kind:dir")) q.put("dir", true);
            else if (word.equals("kind:file")) q.put("dir", false);
            else tokens.add(word);
        }
        q.put("phrase", String.join(" ", tokens));
        tokens.sort(Comparator.comparingInt(String::length).reversed());
        q.put("tokens", tokens);
        return q;
    }

    @SuppressWarnings("unchecked")
    static List<String> tokensOf(Map<String, Object> q) { return (List<String>) q.get("tokens"); }

    static boolean isApp(String name) {
        return name.endsWith(".app") || name.endsWith(".exe") || name.endsWith(".lnk") || name.endsWith(".desktop");
    }

    static String stem(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? name : name.substring(0, dot);
    }

    static double staticScore(String[] e, String name) {
        double score = -0.2 * name.length() - 0.8 * e[1].chars().filter(c -> c == SEP).count();
        if (isApp(name)) score += 40;
        if (isDir(e)) score += 5;
        return score;
    }

    static int matchScore(String name, String token) {
        int i = name.indexOf(token);
        if (i == 0) return 100;
        if (i < 0) return 10;
        return BOUNDARIES.indexOf(name.charAt(i - 1)) >= 0 ? 70 : 50;
    }

    static double score(String[] e, Map<String, Object> q) {
        String name = nameOf(e), phrase = (String) q.get("phrase");
        double score = staticScore(e, name);
        for (String token : tokensOf(q)) score += matchScore(name, token);
        if (!phrase.isEmpty() && (phrase.equals(name) || phrase.equals(stem(name)))) score += 200;
        return score;
    }

    static boolean passesFilters(String[] e, Map<String, Object> q) {
        String ext = (String) q.get("ext");
        if (ext != null && !e[1].endsWith(ext)) return false;
        return q.get("dir") == null || (Boolean) q.get("dir") == isDir(e);
    }

    static Pattern fuzzyPattern(String chars) {
        String gap = "[^" + Pattern.quote(String.valueOf(SEP)) + "]*";
        StringJoiner joiner = new StringJoiner(gap);
        chars.codePoints().forEach(c -> joiner.add(Pattern.quote(Character.toString(c))));
        return Pattern.compile(joiner.toString());
    }

    static List<String[]> filterEntries(List<String[]> entries, Map<String, Object> q, BooleanSupplier cancelled, Pattern fuzzy) {
        List<String[]> found = new ArrayList<>();
        int n = 0;
        for (String[] e : entries) {
            if (n++ % 4096 == 0 && cancelled.getAsBoolean()) return null;
            boolean match = fuzzy != null ? fuzzy.matcher(e[1]).find() : tokensOf(q).stream().allMatch(e[1]::contains);
            if (match && passesFilters(e, q)) {
                found.add(e);
                if (found.size() >= CANDIDATE_CAP) break;
            }
        }
        return found;
    }

    static void addId(Map<String, int[]> map, String key, int id) {
        int[] a = map.get(key);
        if (a == null) map.put(key, a = new int[4]);
        if (a[0] + 1 == a.length) map.put(key, a = Arrays.copyOf(a, a.length * 2));
        a[++a[0]] = id;
    }

    static Map<String, Object> buildIndex(List<String[]> entries) {
        Map<String, int[]> grams = new HashMap<>(), extensions = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (int id = 0; id < entries.size(); id++) {
            String name = nameOf(entries.get(id));
            seen.clear();
            for (int i = 0; i + GRAM <= name.length(); i++) {
                String gram = name.substring(i, i + GRAM);
                if (seen.add(gram)) addId(grams, gram, id);
            }
            int dot = name.lastIndexOf('.');
            if (dot >= 0) addId(extensions, name.substring(dot), id);
        }
        Map<String, Object> index = new ConcurrentHashMap<>();
        index.put("entries", entries);
        index.put("grams", grams);
        index.put("extensions", extensions);
        return index;
    }

    @SuppressWarnings("unchecked")
    static <T> T part(Map<String, Object> index, String key) { return (T) index.get(key); }

    static boolean isFuzzyChar(char c) { return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'); }

    static void buildExtras(Map<String, Object> index) {
        List<String[]> entries = part(index, "entries");
        Map<Character, BitSet> bits = new HashMap<>();
        Map<String, PriorityQueue<double[]>> heaps = new HashMap<>();
        Comparator<double[]> byScore = Arrays::compare;
        Set<String> done = new HashSet<>();
        for (int id = 0; id < entries.size(); id++) {
            String[] e = entries.get(id);
            String name = nameOf(e);
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (isFuzzyChar(c)) bits.computeIfAbsent(c, k -> new BitSet()).set(id);
            }
            double base = staticScore(e, name);
            String stem = stem(name);
            done.clear();
            for (String word : name.split("[ ._\\-]+")) {
                for (int size = 1; size <= 2 && word.length() >= size; size++) {
                    String gram = word.substring(0, size);
                    if (!done.add(gram)) continue;
                    double s = base + matchScore(name, gram);
                    if (gram.equals(name) || gram.equals(stem)) s += 200;
                    PriorityQueue<double[]> heap = heaps.computeIfAbsent(gram, k -> new PriorityQueue<>(byScore));
                    if (heap.size() < SHORT_HEAP_SIZE) heap.add(new double[] {s, id});
                    else if (s > heap.peek()[0]) {
                        heap.poll();
                        heap.add(new double[] {s, id});
                    }
                }
            }
        }
        Map<String, int[]> shortHits = new HashMap<>();
        heaps.forEach((gram, heap) -> shortHits.put(gram, heap.stream().sorted(byScore.reversed())
            .mapToInt(pair -> (int) pair[1]).distinct().limit(SHORT_TOP_K).toArray()));
        index.put("chars", bits);
        index.put("short", shortHits);
    }

    static List<String[]> quickHits(Map<String, Object> index, Map<String, Object> q) {
        Map<String, int[]> map = part(index, "short");
        if (map == null || tokensOf(q).size() != 1 || q.get("ext") != null || q.get("dir") != null) return null;
        int[] ids = map.get(tokensOf(q).get(0));
        if (ids == null || ids.length < SHORT_TOP_K) return null;
        List<String[]> entries = part(index, "entries");
        return Arrays.stream(ids).mapToObj(entries::get).toList();
    }

    static String normalized(String text) { return text.toLowerCase(Locale.ROOT).trim().replaceAll("\\s+", " "); }

    static int[] reusable(Map<String, Object> index, String text, Map<String, Object> q) {
        Object[] last = part(index, "last");
        if (last == null || !normalized(text).startsWith((String) last[0])) return null;
        boolean covered = ((List<?>) last[1]).stream()
            .allMatch(old -> tokensOf(q).stream().anyMatch(t -> t.contains((String) old)));
        return covered ? (int[]) last[2] : null;
    }

    static boolean accept(String[] e, Map<String, Object> q, Pattern regex) {
        String name = nameOf(e);
        boolean match = regex != null ? regex.matcher(name).find() : tokensOf(q).stream().allMatch(name::contains);
        return match && passesFilters(e, q);
    }

    static int[] lookup(Map<String, Object> index, Map<String, Object> q, BooleanSupplier cancelled, int[] candidates) {
        Map<String, int[]> grams = part(index, "grams"), extensions = part(index, "extensions");
        List<String[]> entries = part(index, "entries");
        for (String token : tokensOf(q)) {
            for (int i = 0; i + GRAM <= token.length(); i++) {
                int[] bucket = grams.get(token.substring(i, i + GRAM));
                if (bucket == null) return new int[1];
                if (candidates == null || bucket[0] < candidates[0]) candidates = bucket;
            }
        }
        if (candidates == null) {
            String ext = (String) q.get("ext");
            if (ext == null || !tokensOf(q).isEmpty()) return null;
            candidates = extensions.getOrDefault(ext, new int[1]);
        }
        int[] found = new int[candidates[0] + 1];
        for (int n = 1; n <= candidates[0] && found[0] < CANDIDATE_CAP; n++) {
            if (n % 4096 == 0 && cancelled.getAsBoolean()) return new int[1];
            if (accept(entries.get(candidates[n]), q, null)) found[++found[0]] = candidates[n];
        }
        return found;
    }

    static List<String[]> fuzzySearch(Map<String, Object> index, String text, Map<String, Object> q, BooleanSupplier cancelled) {
        Map<Character, BitSet> map = part(index, "chars");
        if (map == null) return null;
        BitSet combined = null;
        for (char c : text.toCharArray()) {
            if (!isFuzzyChar(c)) continue;
            BitSet set = map.get(c);
            if (set == null) return new ArrayList<>();
            if (combined == null) combined = (BitSet) set.clone();
            else combined.and(set);
        }
        if (combined == null) return null;
        Pattern regex = fuzzyPattern(text);
        List<String[]> entries = part(index, "entries");
        List<String[]> found = new ArrayList<>();
        int n = 0;
        for (int id = combined.nextSetBit(0); id >= 0 && found.size() < CANDIDATE_CAP; id = combined.nextSetBit(id + 1)) {
            if (n++ % 4096 == 0 && cancelled.getAsBoolean()) break;
            if (accept(entries.get(id), q, regex)) found.add(entries.get(id));
        }
        return found;
    }

    static List<String[]> search(List<String[]> entries, String text, BooleanSupplier cancelled, Map<String, Object> index) {
        Map<String, Object> q = parseQuery(text);
        List<String> tokens = tokensOf(q);
        if (tokens.isEmpty() && q.get("ext") == null && q.get("dir") == null) return List.of();
        List<String[]> matches = null;
        if (index != null) {
            List<String[]> quick = quickHits(index, q);
            if (quick != null) return quick;
            int[] ids = lookup(index, q, cancelled, reusable(index, text, q));
            if (cancelled.getAsBoolean()) return List.of();
            if (ids != null) {
                if (!tokens.isEmpty() && q.get("ext") == null && q.get("dir") == null && ids[0] < CANDIDATE_CAP)
                    index.put("last", new Object[] {normalized(text), tokens, ids});
                List<String[]> all = part(index, "entries");
                matches = new ArrayList<>(ids[0]);
                for (int i = 1; i <= ids[0]; i++) matches.add(all.get(ids[i]));
            }
        }
        if (matches == null) matches = filterEntries(entries, q, cancelled, null);
        if (matches == null) return List.of();

        String joined = String.join("", tokens);
        if (FUZZY_FALLBACK && matches.isEmpty() && joined.length() >= MIN_FUZZY_CHARS) {
            List<String[]> fuzzy = index != null ? fuzzySearch(index, joined, q, cancelled) : null;
            matches = fuzzy != null ? fuzzy : filterEntries(entries, q, cancelled, fuzzyPattern(joined));
            if (matches == null || cancelled.getAsBoolean()) return List.of();
        }

        double[] scores = new double[matches.size()];
        for (int i = 0; i < scores.length; i++) scores[i] = score(matches.get(i), q);
        PriorityQueue<Integer> top = new PriorityQueue<>((a, b) ->
            scores[a] != scores[b] ? Double.compare(scores[a], scores[b]) : Integer.compare(b, a));
        for (int i = 0; i < scores.length; i++) {
            top.add(i);
            if (top.size() > MAX_RESULTS) top.poll();
        }
        LinkedList<String[]> out = new LinkedList<>();
        while (!top.isEmpty()) out.addFirst(matches.get(top.poll()));
        return out;
    }

    static final Set<String> FUNCS = Set.of("sqrt", "sin", "cos", "tan", "asin", "acos", "atan", "log", "ln",
        "log10", "log2", "exp", "floor", "ceil", "abs", "round", "radians", "degrees", "factorial");

    static final Pattern TOKEN = Pattern.compile(
        "\\s*((?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:e[+-]?\\d+)?|[a-z]+[0-9]*|\\*\\*|//|[+\\-*/%^(),]|\\S)");

    static Object[] node(String op, Object... rest) {
        Object[] n = new Object[rest.length + 1];
        n[0] = op;
        System.arraycopy(rest, 0, n, 1, rest.length);
        return n;
    }

    static String op(Object[] n) { return (String) n[0]; }

    static Object[] child(Object[] n, int i) { return (Object[]) n[i + 1]; }

    static boolean computes(Object[] n) {
        if (op(n).equals("call") || "+ - * / // % **".contains(op(n)) && n.length == 3) return true;
        return Arrays.stream(n).anyMatch(part -> part instanceof Object[] c && computes(c));
    }

    static Object[] parse(String text, boolean implicit) {
        Deque<String> tokens = new ArrayDeque<>();
        Matcher m = TOKEN.matcher(text);
        while (m.find()) tokens.add(m.group(1));
        Object[] n = parseSum(tokens, implicit, 0);
        if (!tokens.isEmpty()) throw new ArithmeticException("syntax error");
        return n;
    }

    static String peek(Deque<String> tokens) { return tokens.isEmpty() ? "" : tokens.peek(); }

    static boolean eat(Deque<String> tokens, String t) {
        if (!peek(tokens).equals(t)) return false;
        tokens.poll();
        return true;
    }

    static Object[] parseSum(Deque<String> tokens, boolean implicit, int depth) {
        Object[] n = parseTerm(tokens, implicit, depth);
        while (peek(tokens).equals("+") || peek(tokens).equals("-"))
            n = node(tokens.poll(), n, parseTerm(tokens, implicit, depth));
        return n;
    }

    static Object[] parseTerm(Deque<String> tokens, boolean implicit, int depth) {
        Object[] n = parseUnary(tokens, implicit, depth);
        while (true) {
            String t = peek(tokens);
            if (t.equals("*") || t.equals("/") || t.equals("//") || t.equals("%")) {
                tokens.poll();
                n = node(t, n, parseUnary(tokens, implicit, depth));
            } else if (implicit && !t.isEmpty() && (t.equals("(") || Character.isLetterOrDigit(t.charAt(0)))) {
                n = node("*", n, parsePower(tokens, implicit, depth));
            } else return n;
        }
    }

    static Object[] parseUnary(Deque<String> tokens, boolean implicit, int depth) {
        if (depth > 100) throw new ArithmeticException("too deeply nested");
        if (eat(tokens, "-")) return node("neg", (Object) parseUnary(tokens, implicit, depth + 1));
        if (eat(tokens, "+")) return node("pos", (Object) parseUnary(tokens, implicit, depth + 1));
        return parsePower(tokens, implicit, depth);
    }

    static Object[] parsePower(Deque<String> tokens, boolean implicit, int depth) {
        Object[] base = parseAtom(tokens, implicit, depth);
        if (eat(tokens, "**") || (implicit && eat(tokens, "^")))
            return node("**", base, parseUnary(tokens, implicit, depth + 1));
        return base;
    }

    static Object[] parseAtom(Deque<String> tokens, boolean implicit, int depth) {
        String t = peek(tokens);
        if (t.isEmpty()) throw new ArithmeticException("unexpected end");
        tokens.poll();
        if (t.equals("(")) {
            Object[] n = parseSum(tokens, implicit, depth + 1);
            if (!eat(tokens, ")")) throw new ArithmeticException("missing )");
            return n;
        }
        char c = t.charAt(0);
        if (Character.isDigit(c) || (c == '.' && t.length() > 1)) {
            Number v = t.matches("\\d+") ? (Number) new BigInteger(t) : (Number) Double.parseDouble(t);
            return node("num", v);
        }
        if (FUNCS.contains(t)) {
            List<Object> args = new ArrayList<>(List.of(t));
            if (eat(tokens, "(")) {
                while (!eat(tokens, ")")) {
                    args.add(parseSum(tokens, implicit, depth + 1));
                    if (!eat(tokens, ",") && !peek(tokens).equals(")")) throw new ArithmeticException("bad call");
                }
            } else if (implicit) args.add(parseTerm(tokens, implicit, depth + 1));
            else throw new ArithmeticException("function needs parentheses");
            return node("call", args.toArray());
        }
        if (Character.isLetter(c)) return node("var", t);
        throw new ArithmeticException("syntax error");
    }

    static String[] card(String text, String hint, String copy, boolean big) {
        return new String[] {text, hint, copy, big ? "big" : ""};
    }

    static double toDouble(Number n) {
        double d = n.doubleValue();
        if (n instanceof BigInteger && !Double.isFinite(d)) throw new ArithmeticException("too large");
        return d;
    }

    static Number eval(Object[] n, Double x) {
        switch (op(n)) {
            case "num": return (Number) n[1];
            case "var":
                if (n[1].equals("pi")) return Math.PI;
                if (x != null) return x;
                if (n[1].equals("e")) return Math.E;
                if (n[1].equals("tau")) return 2 * Math.PI;
                throw new ArithmeticException("unknown name");
            case "call": return call((String) n[1],
                Arrays.stream(n, 2, n.length).map(a -> eval((Object[]) a, x)).toList());
            case "pos": return eval(child(n, 0), x);
            case "neg": {
                Number v = eval(child(n, 0), x);
                return v instanceof BigInteger i ? (Number) i.negate() : (Number) (-v.doubleValue());
            }
            default: return binary(op(n), eval(child(n, 0), x), eval(child(n, 1), x));
        }
    }

    static Number binary(String op, Number a, Number b) {
        if (a instanceof BigInteger i && b instanceof BigInteger j) {
            switch (op) {
                case "+": return i.add(j);
                case "-": return i.subtract(j);
                case "*":
                    if (i.bitLength() + j.bitLength() > MAX_BITS) throw new ArithmeticException("too large");
                    return i.multiply(j);
                case "//", "%": {
                    BigInteger[] qr = i.divideAndRemainder(j);
                    if (qr[1].signum() != 0 && qr[1].signum() != j.signum()) {
                        qr[0] = qr[0].subtract(BigInteger.ONE);
                        qr[1] = qr[1].add(j);
                    }
                    return op.equals("%") ? qr[1] : qr[0];
                }
                case "**":
                    if (j.abs().compareTo(BigInteger.valueOf(MAX_EXPONENT)) > 0)
                        throw new ArithmeticException("exponent too large");
                    if (j.signum() >= 0) {
                        if ((long) i.bitLength() * j.intValue() > MAX_BITS) throw new ArithmeticException("too large");
                        return i.pow(j.intValue());
                    }
                    break;
                default:
            }
        }
        double p = toDouble(a), q = toDouble(b);
        if (q == 0 && (op.equals("/") || op.equals("//") || op.equals("%")) || p == 0 && q < 0 && op.equals("**"))
            throw new ArithmeticException("division by zero");
        return switch (op) {
            case "+" -> p + q;
            case "-" -> p - q;
            case "*" -> p * q;
            case "/" -> p / q;
            case "//" -> Math.floor(p / q);
            case "%" -> p - q * Math.floor(p / q);
            case "**" -> {
                if (Math.abs(q) > MAX_EXPONENT) throw new ArithmeticException("exponent too large");
                yield Math.pow(p, q);
            }
            default -> throw new ArithmeticException("unsupported operator");
        };
    }

    static BigInteger wholeNumber(double d) {
        if (!Double.isFinite(d)) throw new ArithmeticException("not finite");
        return new BigDecimal(d).toBigInteger();
    }

    static Number call(String name, List<Number> args) {
        int max = name.equals("log") || name.equals("ln") || name.equals("round") ? 2 : 1;
        if (args.isEmpty() || args.size() > max) throw new ArithmeticException("wrong argument count");
        Number a = args.get(0);
        if (name.equals("abs")) return a instanceof BigInteger i ? (Number) i.abs() : (Number) Math.abs(a.doubleValue());
        if ((name.equals("floor") || name.equals("ceil") || name.equals("round")) && a instanceof BigInteger
                && args.size() == 1) return a;
        double v = toDouble(a);
        switch (name) {
            case "factorial": {
                if (v != Math.rint(v) || v < 0 || v > MAX_FACTORIAL) throw new ArithmeticException("bad factorial");
                BigInteger f = BigInteger.ONE;
                for (int i = 2; i <= (int) v; i++) f = f.multiply(BigInteger.valueOf(i));
                return f;
            }
            case "floor": return wholeNumber(Math.floor(v));
            case "ceil": return wholeNumber(Math.ceil(v));
            case "round": {
                if (args.size() == 1) return wholeNumber(Math.rint(v));
                if (!(args.get(1) instanceof BigInteger digits)) throw new ArithmeticException("bad digits");
                if (!Double.isFinite(v)) return v;
                int places = digits.max(BigInteger.valueOf(-400)).min(BigInteger.valueOf(400)).intValue();
                double r = new BigDecimal(v).setScale(places, RoundingMode.HALF_EVEN).doubleValue();
                return a instanceof BigInteger ? (Number) wholeNumber(r) : (Number) r;
            }
            case "log", "ln": return args.size() == 2 ? Math.log(v) / Math.log(toDouble(args.get(1))) : Math.log(v);
            default: return switch (name) {
                case "sqrt" -> Math.sqrt(v);
                case "sin" -> Math.sin(v);
                case "cos" -> Math.cos(v);
                case "tan" -> Math.tan(v);
                case "asin" -> Math.asin(v);
                case "acos" -> Math.acos(v);
                case "atan" -> Math.atan(v);
                case "log10" -> Math.log10(v);
                case "log2" -> Math.log(v) / Math.log(2);
                case "exp" -> Math.exp(v);
                case "radians" -> Math.toRadians(v);
                case "degrees" -> Math.toDegrees(v);
                default -> throw new ArithmeticException("unknown function");
            };
        }
    }


    static final Pattern MATH_PREFIX = Pattern.compile(
        "^(?:what\\s+is|what's|whats|calculate|calc|compute|evaluate|solve)\\s+");

    static String general(double v, int precision) {
        if (v == 0) return "0";
        BigDecimal d = new BigDecimal(v).round(new MathContext(precision, RoundingMode.HALF_EVEN)).stripTrailingZeros();
        int exp = d.precision() - d.scale() - 1;
        if (exp >= -4 && exp < precision) return d.toPlainString();
        return d.movePointLeft(exp).toPlainString() + String.format(Locale.ROOT, "e%+03d", exp);
    }

    static String formatNumber(Number v) {
        if (v instanceof BigInteger i) {
            String s = i.toString();
            return i.abs().toString().length() <= 30 ? s : general(toDouble(i), 10);
        }
        double d = v.doubleValue();
        if (!Double.isFinite(d)) throw new ArithmeticException("not finite");
        if (d == Math.rint(d) && Math.abs(d) < 1e15) return Long.toString((long) d);
        return general(d, 12);
    }

    static String[] calculate(String text) {
        String expr = MATH_PREFIX.matcher(text.toLowerCase(Locale.ROOT).strip()).replaceFirst("");
        expr = expr.replaceAll("[=? ]+$", "").strip()
            .replaceAll("(\\d+(?:\\.\\d+)?)\\s*%\\s*of\\s*(\\d+(?:\\.\\d+)?)", "($1/100*$2)")
            .replace("^", "**").replace("\u00d7", "*").replace("\u00f7", "/");
        if (expr.isEmpty() || expr.length() > MAX_MATH_CHARS || !expr.matches("[0-9a-z\\s+\\-*/%().,]+")) return null;
        try {
            Object[] tree = parse(expr, false);
            if (!computes(tree)) return null;
            String result = formatNumber(eval(tree, null));
            return card("= " + result, text.strip() + "  \u00b7  click to copy", result, true);
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }


    static final Set<String> EQ_WORDS = Set.of("sqrt", "sin", "cos", "tan", "log", "ln", "exp", "pi", "abs");

    static String[] splitEquation(String text) {
        String expr = MATH_PREFIX.matcher(text.toLowerCase(Locale.ROOT).strip()).replaceFirst("");
        if (expr.length() > MAX_MATH_CHARS || expr.chars().filter(c -> c == '=').count() != 1
                || !expr.matches("[0-9a-z\\s+\\-*/^().=]+")) return null;
        String[] sides = expr.split("=", -1);
        if (sides[0].isBlank() || sides[1].isBlank()) return null;
        boolean hasVariable = false;
        Matcher m = Pattern.compile("[a-z]+").matcher(expr);
        while (m.find()) {
            String w = m.group();
            if (w.length() > 1 && !EQ_WORDS.contains(w)) return null;
            if (w.length() == 1) hasVariable = true;
        }
        return hasVariable ? new String[] {sides[0].strip(), sides[1].strip()} : null;
    }

    static void variables(Object[] n, Set<String> out) {
        if (op(n).equals("var") && !n[1].equals("pi")) out.add((String) n[1]);
        for (Object part : n) if (part instanceof Object[] c) variables(c, out);
    }

    static double[] polynomial(Object[] n) {
        Set<String> vars = new HashSet<>();
        variables(n, vars);
        if (vars.isEmpty()) return new double[] {toDouble(eval(n, null)), 0, 0};
        if (op(n).equals("var")) return new double[] {0, 1, 0};
        if (op(n).equals("call")) return null;
        double[] a = polynomial(child(n, 0));
        if (a == null) return null;
        if (op(n).equals("pos")) return a;
        if (op(n).equals("neg")) return new double[] {-a[0], -a[1], -a[2]};
        double[] b = polynomial(child(n, 1));
        if (b == null) return null;
        boolean constant = b[1] == 0 && b[2] == 0;
        switch (op(n)) {
            case "+": return new double[] {a[0] + b[0], a[1] + b[1], a[2] + b[2]};
            case "-": return new double[] {a[0] - b[0], a[1] - b[1], a[2] - b[2]};
            case "/": return constant && b[0] != 0 ? new double[] {a[0] / b[0], a[1] / b[0], a[2] / b[0]} : null;
            case "*":
                if (a[2] * b[1] != 0 || a[1] * b[2] != 0 || a[2] * b[2] != 0) return null;
                return new double[] {a[0] * b[0], a[0] * b[1] + a[1] * b[0], a[0] * b[2] + a[1] * b[1] + a[2] * b[0]};
            case "**": {
                if (!constant || b[0] != Math.rint(b[0]) || b[0] < 0 || b[0] > 2) return null;
                if (b[0] == 0) return new double[] {1, 0, 0};
                if (b[0] == 1) return a;
                return a[2] != 0 ? null : new double[] {a[0] * a[0], 2 * a[0] * a[1], a[1] * a[1]};
            }
            default: return null;
        }
    }

    static String solution(double v) {
        if (Math.abs(v) < 1e-12) return "0";
        String approx = general(v, 6);
        for (int den = 1; den <= 1000; den++) {
            double num = v * den;
            if (Math.abs(num - Math.rint(num)) < 1e-9 * Math.max(1, Math.abs(num)) && Math.rint(num) != 0) {
                String exact = (long) Math.rint(num) + (den == 1 ? "" : "/" + den);
                return exact.equals(approx) ? exact : exact + " \u2248 " + approx;
            }
        }
        return approx;
    }

    static List<Double> numericRoots(DoubleUnaryOperator f) {
        List<Double> roots = new ArrayList<>();
        double step = 0.01, prevX = -1000, prevY = f.applyAsDouble(prevX);
        for (int i = 1; i <= 200_000 && roots.size() < 8; i++) {
            double x = (i - 100_000) * step, y = f.applyAsDouble(x);
            double root = Double.NaN;
            if (y == 0) root = x;
            else if (prevY * y < 0) {
                double lo = prevX, hi = x;
                for (int k = 0; k < 80; k++) {
                    double mid = (lo + hi) / 2;
                    if (f.applyAsDouble(lo) * f.applyAsDouble(mid) <= 0) hi = mid;
                    else lo = mid;
                }
                if (Math.abs(f.applyAsDouble(lo)) < 1e-6) root = lo;
            }
            if (!Double.isNaN(root)) roots.add(root);
            prevX = x;
            prevY = y;
        }
        return roots;
    }

    static String[] solveEquation(String text) {
        String[] sides = splitEquation(text);
        if (sides == null) return null;
        try {
            Object[] tree = node("-", parse(sides[0], true), parse(sides[1], true));
            Set<String> vars = new HashSet<>();
            variables(tree, vars);
            if (vars.size() != 1) return null;
            String v = vars.iterator().next();
            List<String> answers = new ArrayList<>();
            double[] p = polynomial(tree);
            if (p == null) {
                for (double r : numericRoots(x -> toDouble(eval(tree, x)))) answers.add(solution(r));
                if (answers.isEmpty()) return null;
            } else if (p[2] != 0) {
                double disc = p[1] * p[1] - 4 * p[2] * p[0], mid = -p[1] / (2 * p[2]);
                double half = Math.sqrt(Math.abs(disc)) / Math.abs(2 * p[2]);
                if (disc == 0) answers.add(solution(mid));
                else if (disc > 0) {
                    answers.add(solution(mid - half));
                    answers.add(solution(mid + half));
                } else {
                    String re = mid == 0 ? "" : general(mid, 6) + " ";
                    String im = half == 1 ? "i" : general(half, 6) + "*i";
                    answers.add(re + "-" + (re.isEmpty() ? "" : " ") + im);
                    answers.add(re + (re.isEmpty() ? "" : "+ ") + im);
                }
            } else if (p[1] != 0) answers.add(solution(-p[0] / p[1]));
            else if (p[0] == 0) return null;

            String hint = text.strip() + "  \u00b7  click to copy";
            if (answers.isEmpty()) return card("No solution", hint, "No solution", false);
            String joined = String.join(",  ", answers.stream().map(s -> v + " = " + s).toList());
            return card(joined, hint, joined, true);
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    static final Set<String> QUESTION_WORDS = Set.of("who", "whom", "whose", "what", "whats", "what's", "when",
        "where", "why", "how", "which", "is", "are", "was", "were", "do", "does", "did", "can", "could",
        "should", "would", "will");
    static final Set<String> STOP_WORDS = Set.of("the", "and", "for", "with", "that", "this", "from", "about",
        "who", "what", "when", "where", "why", "how", "which", "are", "was", "were", "does", "did", "has",
        "have", "can", "will");

    static boolean isQuestion(String text) {
        String lower = text.strip().toLowerCase(Locale.ROOT);
        if (lower.isEmpty() || lower.contains("ext:") || lower.contains("kind:")) return false;
        String[] words = lower.split("\\s+");
        return lower.endsWith("?") || words.length >= 3 && QUESTION_WORDS.contains(words[0]);
    }

    static String encode(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(WEB_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NORMAL).build();

    static Map<?, ?> getJson(String url) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(WEB_TIMEOUT)
            .header("User-Agent", USER_AGENT).header("Accept", "application/json").build();
        try {
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 400) return null;
            return json(response.body(), new int[1]) instanceof Map<?, ?> map ? map : null;
        } catch (javax.net.ssl.SSLHandshakeException e) {
            throw new IOException("SSL certificate check failed. Check your Java certificate store.");
        } catch (HttpTimeoutException e) {
            throw new IOException("The request timed out.");
        } catch (IOException e) {
            throw new IOException("Check your internet connection.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    static char nextChar(String s, int[] i) {
        while (Character.isWhitespace(s.charAt(i[0]))) i[0]++;
        return s.charAt(i[0]++);
    }

    static Object json(String s, int[] i) {
        char c = nextChar(s, i);
        if (c == '"') return jsonString(s, i);
        if (c == '{') {
            Map<String, Object> map = new HashMap<>();
            if (nextChar(s, i) == '}') return map;
            i[0]--;
            do {
                nextChar(s, i);
                String key = jsonString(s, i);
                nextChar(s, i);
                map.put(key, json(s, i));
            } while (nextChar(s, i) == ',');
            return map;
        }
        if (c == '[') {
            List<Object> list = new ArrayList<>();
            if (nextChar(s, i) == ']') return list;
            i[0]--;
            do list.add(json(s, i)); while (nextChar(s, i) == ',');
            return list;
        }
        int start = i[0] - 1;
        while (i[0] < s.length() && ",}] \n\r\t".indexOf(s.charAt(i[0])) < 0) i[0]++;
        String word = s.substring(start, i[0]);
        return switch (word) {
            case "true" -> true;
            case "false" -> false;
            case "null" -> null;
            default -> Double.parseDouble(word);
        };
    }

    static String jsonString(String s, int[] i) {
        StringBuilder out = new StringBuilder();
        for (char c = s.charAt(i[0]++); c != '"'; c = s.charAt(i[0]++)) {
            if (c != '\\') { out.append(c); continue; }
            char e = s.charAt(i[0]++);
            if (e == 'u') {
                out.append((char) Integer.parseInt(s.substring(i[0], i[0] + 4), 16));
                i[0] += 4;
            } else out.append(e == 'n' ? '\n' : e == 't' ? '\t' : e == 'r' ? '\r' : e == 'b' ? '\b'
                    : e == 'f' ? '\f' : e);
        }
        return out.toString();
    }

    static String trimAnswer(String text) {
        text = text.strip().replaceAll("\\s+", " ");
        if (text.length() <= ANSWER_MAX_CHARS) return text;
        String cut = text.substring(0, ANSWER_MAX_CHARS);
        int end = Math.max(cut.lastIndexOf(". "), Math.max(cut.lastIndexOf("! "), cut.lastIndexOf("? ")));
        if (end > ANSWER_MAX_CHARS / 2) return cut.substring(0, end + 1);
        int space = cut.lastIndexOf(' ');
        return (space < 0 ? cut : cut.substring(0, space)) + "\u2026";
    }

    static String nonBlank(Map<?, ?> map, String key) {
        return map != null && map.get(key) instanceof String s && !s.isBlank() ? s : null;
    }

    static String[] duckDuckGo(String question) throws IOException {
        Map<?, ?> data = getJson("https://api.duckduckgo.com/?q=" + encode(question)
            + "&format=json&no_html=1&skip_disambig=1&t=pyspotlight");
        for (String key : List.of("Answer", "AbstractText", "Definition")) {
            String value = nonBlank(data, key);
            if (value == null) continue;
            String source = key.equals("Answer") ? null : nonBlank(data, "AbstractSource");
            String text = trimAnswer(value);
            return card(text, (source == null ? "DuckDuckGo" : source) + "  \u00b7  click to copy", text, false);
        }
        return null;
    }

    static String[] wikipedia(String question) throws IOException {
        String topic = question.toLowerCase(Locale.ROOT).replaceFirst(
            "^(?:who|what|when|where|why|how|which)(?:'s|\\s+(?:is|are|was|were|did|does|do))?\\s+", "");
        if (topic.isEmpty()) topic = question;
        Map<?, ?> data = getJson("https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch="
            + encode(topic) + "&srlimit=1&srprop=&format=json");
        if (data == null || !(data.get("query") instanceof Map<?, ?> query)
                || !(query.get("search") instanceof List<?> hits) || hits.isEmpty()
                || !(hits.get(0) instanceof Map<?, ?> hit)) return null;
        String title = nonBlank(hit, "title");
        if (title == null) return null;
        List<String> terms = new ArrayList<>();
        Matcher m = Pattern.compile("\\w+", Pattern.UNICODE_CHARACTER_CLASS).matcher(topic.toLowerCase(Locale.ROOT));
        while (m.find()) if (m.group().length() >= 3 && !STOP_WORDS.contains(m.group())) terms.add(m.group());
        String lowerTitle = title.toLowerCase(Locale.ROOT);
        if (!terms.isEmpty() && terms.stream().noneMatch(lowerTitle::contains)) return null;
        Map<?, ?> summary = getJson("https://en.wikipedia.org/api/rest_v1/page/summary/"
            + encode(title.replace(' ', '_')).replace("+", "%20"));
        if (summary == null || "disambiguation".equals(summary.get("type"))) return null;
        String extract = nonBlank(summary, "extract");
        if (extract == null) return null;
        String text = trimAnswer(extract);
        return card(text, "Wikipedia: " + title + "  \u00b7  click to copy", text, false);
    }

    static String[] webAnswer(String question) {
        String cleaned = question.strip().replaceAll("\\?+$", "").strip();
        try {
            String[] card = duckDuckGo(cleaned);
            return card != null ? card : wikipedia(cleaned);
        } catch (IOException e) {
            return card("Couldn't reach the web", e.getMessage(), "", false);
        }
    }

    static final Color BG = new Color(0x1c1c1e), PANEL = new Color(0x242426), LINE = new Color(0x38383a);
    static final Color TEXT = new Color(0xf2f2f7), MUTED = new Color(0x8e8e93), SELECTED = new Color(0x3a3a3c);

    static List<String> roots;
    static Path db;
    static final ExecutorService searcher = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r);
        t.setDaemon(true);
        return t;
    });
    static final AtomicBoolean indexing = new AtomicBoolean();
    static volatile List<String[]> entries = Collections.synchronizedList(new ArrayList<>());
    static volatile Map<String, Object> index;
    static volatile int generation;

    static List<String[]> rows = new ArrayList<>();
    static List<String[]> fileHits = List.of();
    static String query = "", mode = "", summary = "";
    static String[] card;

    static JFrame frame;
    static JTextField field;
    static JPanel header, drawer, cardPanel;
    static JTextArea answer, hint;
    static JLabel status;
    static DefaultTableModel model;
    static JTable table;
    static JScrollPane scroll;
    static javax.swing.Timer debounce, slow;

    static Font font(int style, int points) { return new Font(Font.SANS_SERIF, style, points * 4 / 3); }

    static JTextArea wrapping(int size, Color color) {
        JTextArea area = new JTextArea();
        area.setEditable(false);
        area.setFocusable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setOpaque(false);
        area.setForeground(color);
        area.setFont(font(Font.PLAIN, size));
        area.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return area;
    }

    void createWindow(boolean decorated) {
        frame = new JFrame("Spotlight");
        field = new JTextField();
        header = new JPanel(new BorderLayout());
        drawer = new JPanel(new BorderLayout());
        cardPanel = new JPanel(new BorderLayout(0, 4));
        answer = wrapping(13, TEXT);
        hint = wrapping(10, MUTED);
        status = new JLabel();
        model = new DefaultTableModel(new Object[] {"title", "path", "kind"}, 0);
        table = new JTable(model);
        table.setDefaultEditor(Object.class, null);
        scroll = new JScrollPane(table);
        debounce = new javax.swing.Timer(DEBOUNCE_MS, e -> triggerSearch());
        frame.setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);
        frame.setAlwaysOnTop(true);
        if (!decorated && !MAC) frame.setUndecorated(true);

        field.setFont(font(Font.PLAIN, 22));
        field.setBackground(BG);
        field.setForeground(TEXT);
        field.setCaretColor(TEXT);
        field.setBorder(null);
        header.setBackground(BG);
        header.setBorder(BorderFactory.createEmptyBorder(16, 22, 16, 22));
        header.add(field);

        cardPanel.setBackground(PANEL);
        cardPanel.setBorder(BorderFactory.createEmptyBorder(12, 22, 12, 22));
        cardPanel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        cardPanel.add(answer, BorderLayout.CENTER);
        cardPanel.add(hint, BorderLayout.SOUTH);

        table.setTableHeader(null);
        table.setFont(font(Font.PLAIN, 13));
        table.setRowHeight(table.getFontMetrics(table.getFont()).getHeight() + 14);
        table.setBackground(PANEL);
        table.setForeground(TEXT);
        table.setSelectionBackground(SELECTED);
        table.setSelectionForeground(Color.WHITE);
        table.setShowGrid(false);
        table.setIntercellSpacing(new Dimension(0, 0));
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setFocusable(false);
        int[] widths = {300, 340, 90};
        for (int i = 0; i < 3; i++) table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        table.getColumnModel().getColumn(2).setMaxWidth(120);
        DefaultTableCellRenderer right = new DefaultTableCellRenderer();
        right.setHorizontalAlignment(SwingConstants.RIGHT);
        table.getColumnModel().getColumn(2).setCellRenderer(right);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getVerticalScrollBar().setPreferredSize(new Dimension(0, 0));
        scroll.getViewport().setBackground(PANEL);

        status.setOpaque(true);
        status.setBackground(PANEL);
        status.setForeground(MUTED);
        status.setFont(font(Font.PLAIN, 10));
        status.setBorder(BorderFactory.createEmptyBorder(6, 16, 6, 16));

        drawer.setBackground(PANEL);
        drawer.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, LINE));
        drawer.add(cardPanel, BorderLayout.NORTH);
        drawer.add(scroll, BorderLayout.CENTER);
        drawer.add(status, BorderLayout.SOUTH);
        drawer.setVisible(false);

        JPanel content = new JPanel(new BorderLayout());
        content.setBorder(BorderFactory.createLineBorder(LINE));
        content.add(header, BorderLayout.NORTH);
        content.add(drawer, BorderLayout.CENTER);
        frame.setContentPane(content);
        bindEvents();
    }

    void bindEvents() {
        debounce.setRepeats(false);
        field.addKeyListener(this);
        field.getDocument().addDocumentListener(this);
        for (Component c : new Component[] {cardPanel, answer, hint, table}) c.addMouseListener(this);
    }

    @Override public void insertUpdate(DocumentEvent e) { debounce.restart(); }
    @Override public void removeUpdate(DocumentEvent e) { debounce.restart(); }
    @Override public void changedUpdate(DocumentEvent e) { debounce.restart(); }

    @Override public void keyTyped(KeyEvent e) {}
    @Override public void keyReleased(KeyEvent e) {}

    @Override public void keyPressed(KeyEvent e) {
        boolean shortcut = MAC ? e.isMetaDown() : e.isControlDown();
        switch (e.getKeyCode()) {
            case KeyEvent.VK_DOWN -> move(1);
            case KeyEvent.VK_UP -> move(-1);
            case KeyEvent.VK_PAGE_DOWN -> move(VISIBLE_ROWS);
            case KeyEvent.VK_PAGE_UP -> move(-VISIBLE_ROWS);
            case KeyEvent.VK_ENTER -> openSelected(shortcut);
            case KeyEvent.VK_ESCAPE -> System.exit(0);
            case KeyEvent.VK_C -> {
                if (!shortcut || !e.isShiftDown()) return;
                copySelectedPath();
            }
            case KeyEvent.VK_R -> {
                if (!shortcut) return;
                startIndexing(false);
            }
            default -> { return; }
        }
        e.consume();
    }

    @Override public void mouseEntered(MouseEvent e) {}
    @Override public void mouseExited(MouseEvent e) {}

    @Override public void mousePressed(MouseEvent e) {
        if (e.getSource() == table) popup(e);
        else copyCard();
    }

    @Override public void mouseReleased(MouseEvent e) {
        if (e.getSource() == table) popup(e);
    }

    @Override public void mouseClicked(MouseEvent e) {
        if (e.getSource() == table && SwingUtilities.isLeftMouseButton(e) && e.getClickCount() == 2) openSelected(false);
    }

    void popup(MouseEvent e) {
        int row = table.rowAtPoint(e.getPoint());
        if (!e.isPopupTrigger() || row < 0) return;
        table.setRowSelectionInterval(row, row);
        JPopupMenu menu = new JPopupMenu();
        menu.add("Open").addActionListener(a -> openSelected(false));
        menu.add("Show in folder").addActionListener(a -> openSelected(true));
        menu.add("Copy path").addActionListener(a -> copySelectedPath());
        menu.show(table, e.getX(), e.getY());
    }

    void show() {
        fitHeight();
        Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
        frame.setLocation((screen.width - WIDTH) / 2, screen.height / 5);
        frame.setVisible(true);
        field.requestFocusInWindow();
        startIndexing(true);
        new javax.swing.Timer(200, e -> updateStatus()).start();
        new javax.swing.Timer(REINDEX_MS, e -> startIndexing(false)).start();
    }

    void startIndexing(boolean loadCache) {
        if (!indexing.compareAndSet(false, true)) return;
        Thread thread = new Thread(() -> {
            try {
                if (loadCache) {
                    List<String[]> cached = loadIndex(db);
                    entries = Collections.synchronizedList(cached);
                    SwingUtilities.invokeLater(this::rerunSearch);
                    if (!cached.isEmpty()) {
                        Map<String, Object> built = buildIndex(cached);
                        index = built;
                        buildExtras(built);
                    }
                }
                List<String[]> target = entries.isEmpty() ? entries : Collections.synchronizedList(new ArrayList<>());
                crawl(roots, target);
                List<String[]> snapshot;
                synchronized (target) { snapshot = new ArrayList<>(target); }
                entries = snapshot;
                Map<String, Object> fresh = buildIndex(snapshot);
                index = fresh;
                SwingUtilities.invokeLater(this::rerunSearch);
                buildExtras(fresh);
                saveIndex(db, snapshot);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                indexing.set(false);
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    void rerunSearch() {
        String text = field.getText().strip();
        if (!text.isEmpty()) runFileSearch(text, generation);
    }

    void runFileSearch(String text, int gen) {
        searcher.execute(() -> {
            if (gen != generation) return;
            long start = System.nanoTime();
            Map<String, Object> current = index;
            List<String[]> list = entries;
            if (current == null) synchronized (list) { list = new ArrayList<>(list); }
            List<String[]> hits = search(list, text, () -> gen != generation, current);
            double ms = (System.nanoTime() - start) / 1e6;
            SwingUtilities.invokeLater(() -> {
                if (gen != generation) return;
                fileHits = hits;
                refresh(ms, false);
            });
        });
    }

    void startSlowLookup(int gen, String lookupMode, String text) {
        if (gen != generation) return;
        Thread thread = new Thread(() -> {
            String[] result = lookupMode.equals("equation") ? solveEquation(text) : webAnswer(text);
            SwingUtilities.invokeLater(() -> {
                if (gen != generation) return;
                card = result;
                if (result == null && mode.equals("equation")) mode = "";
                else if (result == null && mode.equals("question"))
                    card = card("No instant answer found", "Try the Google search below", "", false);
                refresh(null, true);
            });
        });
        thread.setDaemon(true);
        thread.start();
    }

    void triggerSearch() {
        int gen = ++generation;
        String text = field.getText().strip();
        if (slow != null) slow.stop();
        if (text.isEmpty()) {
            rows = new ArrayList<>();
            fileHits = List.of();
            card = null;
            mode = query = "";
            model.setRowCount(0);
            drawer.setVisible(false);
            fitHeight();
            return;
        }
        query = text;
        card = calculate(text);
        if (card != null) mode = "math";
        else if (splitEquation(text) != null) {
            mode = "equation";
            card = card("Solving\u2026", "Working it out", "", false);
        } else if (isQuestion(text)) {
            mode = "question";
            card = card("Looking that up\u2026", "Searching online", "", false);
        } else mode = "";

        if (mode.equals("equation") || mode.equals("question")) {
            String lookupMode = mode;
            slow = new javax.swing.Timer(SLOW_LOOKUP_MS, e -> startSlowLookup(gen, lookupMode, text));
            slow.setRepeats(false);
            slow.start();
        }
        refresh(null, true);
        runFileSearch(text, gen);
    }

    List<String[]> buildRows() {
        List<String[]> out = new ArrayList<>();
        for (String[] e : fileHits) {
            File file = new File(e[0]);
            String name = file.getName().isEmpty() ? e[0] : file.getName();
            String parent = file.getParent() == null ? "" : file.getParent();
            out.add(new String[] {"", e[0], name, shortenHome(parent), kindLabel(e[0], isDir(e))});
        }
        boolean google = mode.equals("question") || out.isEmpty() && !mode.equals("math") && !mode.equals("equation");
        if (!query.isEmpty() && google) {
            String shown = query.length() <= 44 ? query : query.substring(0, 43).stripTrailing() + "\u2026";
            out.add(new String[] {"url", "https://www.google.com/search?q=" + encode(query),
                "Search Google", "\"" + shown + "\"", "Web"});
        }
        return out;
    }

    void refresh(Double ms, boolean keepSelection) {
        int previous = Math.max(table.getSelectedRow(), 0);
        rows = buildRows();
        model.setRowCount(0);
        for (String[] r : rows) model.addRow(new Object[] {r[2], r[3], r[4]});
        if (!rows.isEmpty()) select(keepSelection ? previous : 0);
        if (ms != null) {
            int count = fileHits.size();
            if (count > 0) summary = String.format("%d %s in %.0f ms", count, count == 1 ? "result" : "results", ms);
            else summary = mode.equals("math") || mode.equals("equation") ? "" : "No files found";
        }
        cardPanel.setVisible(card != null);
        if (card != null) {
            answer.setFont(font(card[3].isEmpty() ? Font.PLAIN : Font.BOLD, card[3].isEmpty() ? 13 : 24));
            answer.setText(card[0]);
            hint.setText(card[1]);
            answer.setSize(WIDTH - 44, Short.MAX_VALUE);
            hint.setSize(WIDTH - 44, Short.MAX_VALUE);
        }
        drawer.setVisible(!rows.isEmpty() || card != null);
        updateStatus();
        fitHeight();
    }

    void updateStatus() {
        if (!drawer.isVisible()) return;
        StringJoiner text = new StringJoiner("  \u00b7  ");
        if (!summary.isEmpty()) text.add(summary);
        text.add(String.format("%,d items indexed", entries.size()));
        if (indexing.get()) text.add("updating index");
        status.setText(text.toString());
    }

    void fitHeight() {
        int visible = Math.min(rows.size(), VISIBLE_ROWS);
        scroll.setPreferredSize(new Dimension(WIDTH - 2, visible * table.getRowHeight()));
        drawer.revalidate();
        frame.pack();
        frame.setSize(WIDTH, frame.getPreferredSize().height);
        frame.validate();
    }

    void select(int i) {
        int row = Math.max(0, Math.min(rows.size() - 1, i));
        table.setRowSelectionInterval(row, row);
        table.scrollRectToVisible(table.getCellRect(row, 0, true));
    }

    void move(int step) {
        if (!rows.isEmpty()) select(table.getSelectedRow() + step);
    }

    String[] selectedRow() {
        int i = table.getSelectedRow();
        return i >= 0 && i < rows.size() ? rows.get(i) : null;
    }

    void copyText(String value) {
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(value), null);
        status.setText("Copied to clipboard");
    }

    void copyCard() {
        if (card != null && !card[2].isEmpty()) copyText(card[2]);
    }

    void copySelectedPath() {
        String[] row = selectedRow();
        if (row == null) copyCard();
        else copyText(row[1]);
    }

    void openSelected(boolean showInFolder) {
        String[] row = selectedRow();
        if (row == null) {
            copyCard();
            return;
        }
        try {
            if (row[0].equals("url")) Desktop.getDesktop().browse(URI.create(row[1]));
            else if (showInFolder) reveal(row[1]);
            else openItem(row[1]);
            System.exit(0);
        } catch (IOException | RuntimeException e) {
            status.setText("Could not open: " + e.getMessage());
        }
    }

    public static void main(String[] args) throws IOException {
        List<String> roots = new ArrayList<>();
        boolean rebuild = false, decorated = false, readingRoots = false;
        for (String arg : args) {
            if (arg.startsWith("--")) readingRoots = false;
            switch (arg) {
                case "--roots" -> readingRoots = true;
                case "--rebuild" -> rebuild = true;
                case "--decorated" -> decorated = true;
                default -> {
                    if (!readingRoots) {
                        System.err.println("usage: java Spotlight.java [--roots DIR...] [--rebuild] [--decorated]");
                        System.exit(2);
                    }
                    roots.add(Path.of(arg).toAbsolutePath().toString());
                }
            }
        }
        if (Spotlight.roots == null) Spotlight.roots = roots.isEmpty() ? defaultRoots() : roots;
        db = cacheDir().resolve("index.bin");
        if (rebuild) Files.deleteIfExists(db);

        boolean frameDecorated = decorated;
        SwingUtilities.invokeLater(() -> {
            Spotlight app = new Spotlight();
            app.createWindow(frameDecorated);
            app.show();
        });
    }
}
