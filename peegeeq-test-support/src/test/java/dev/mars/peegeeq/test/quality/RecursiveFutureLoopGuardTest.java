package dev.mars.peegeeq.test.quality;

/*
 * Copyright 2026 Mark Andrew Ray-Smith Cityline Ltd
 */

import dev.mars.peegeeq.test.categories.TestCategories;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * CI guard test: a loop of asynchronous steps must not call itself through a Future combinator.
 *
 * <h2>Why this guard exists</h2>
 * <p>A loop written as {@code step().compose(again -> again ? loop() : done)} returns each round's
 * Future from the round before it, so it builds one nested Future per round. The stack does not grow
 * while the rounds run, but when the last round finishes, its completion passes back through every
 * nested Future in one call on one thread. About 2,700 nested Futures overflowed a 1 MB event-loop
 * stack (defect D47): Vert.x logged nothing, the loop's Future never completed, and the caller waited
 * for ever. A backfill, a bitemporal replay, and the native consumer's drain had this shape with no
 * bound on the number of rounds (D49 to D51). Such a loop uses
 * {@code dev.mars.peegeeq.api.async.AsyncLoop}, which completes one Future for the whole loop.</p>
 *
 * <h2>What it flags</h2>
 * <p>A call of a method to itself, by its name unqualified or through {@code this.}, inside the
 * parentheses of {@code .compose(}, {@code .transform(}, {@code .eventually(}, {@code .flatMap(} or
 * {@code .andThen(} within that method's body. A self-call from a plain callback, such as
 * {@code onSuccess} or a timer handler, is not flagged: its Future is not returned to the round
 * before. Mutual recursion through a second method is not detected.</p>
 *
 * <h2>Ratchet</h2>
 * <p>The baseline {@code quality/recursive-future-loop-baseline.csv} lists each method that already
 * has the shape, with a comment that names the bound on its rounds, for example a retry limit or a
 * poll deadline. A new method with the shape, or a higher count in a listed one, fails the build; so
 * does a listed method that no longer has the shape, until its row is removed.</p>
 */
@Tag(TestCategories.CORE)
class RecursiveFutureLoopGuardTest {

    private static final String BASELINE_RESOURCE = "/quality/recursive-future-loop-baseline.csv";

    /** The Future combinators whose function's returned Future completes the combinator's own. */
    private static final Set<String> NESTING_COMBINATORS = Set.of("compose", "transform", "eventually", "flatMap", "andThen");

    /** Keywords that the method-header pattern can match and that are not method names. */
    private static final Set<String> NOT_METHOD_NAMES = Set.of(
            "if", "for", "while", "switch", "catch", "synchronized", "return", "new", "try", "else", "do");

    /**
     * A method or constructor header followed by its opening brace. Masked comments and
     * literals retain their length. Match parameter text in runs to avoid one regex stack
     * frame per character. Neither alternative can consume the closing parenthesis of
     * the parameter list, so the repetitions can be possessive.
     */
    private static final Pattern METHOD_HEADER = Pattern.compile(
            "\\b([A-Za-z_$][A-Za-z0-9_$]*)\\s*\\((?:[^;{}()]++|\\([^;{}()]*+\\))*+\\)\\s*(throws\\s+[\\w.$,\\s]+)?\\{");

    @Test
    void recursiveFutureLoopsMatchBaseline() throws IOException {
        Path workspaceRoot = locateWorkspaceRoot();
        Map<String, Integer> baseline = loadBaseline();
        Map<String, Integer> actual = scanWorkspace(workspaceRoot);

        List<String> regressions = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        for (Map.Entry<String, Integer> e : actual.entrySet()) {
            int allowed = baseline.getOrDefault(e.getKey(), 0);
            if (e.getValue() > allowed) {
                regressions.add("  REGRESSION  " + e.getKey() + "  actual=" + e.getValue() + "  allowed=" + allowed);
            }
        }
        for (Map.Entry<String, Integer> e : baseline.entrySet()) {
            int found = actual.getOrDefault(e.getKey(), 0);
            if (e.getValue() > found) {
                stale.add("  STALE       " + e.getKey() + "  actual=" + found + "  baselined=" + e.getValue()
                        + "  -> update or delete the row in recursive-future-loop-baseline.csv");
            }
        }
        if (regressions.isEmpty() && stale.isEmpty()) {
            return;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Recursive Future loop guard FAILED.\n")
          .append("A method that calls itself inside .compose/.transform/.eventually/.flatMap/.andThen nests one\n")
          .append("Future per round; the completion of the last round can overflow the thread stack (D47).\n")
          .append("Use dev.mars.peegeeq.api.async.AsyncLoop.repeatWhile for a loop of asynchronous rounds.\n")
          .append("Baseline: peegeeq-test-support/src/test/resources/quality/recursive-future-loop-baseline.csv\n\n");
        if (!regressions.isEmpty()) {
            sb.append("Regressions (new or increased recursive Future loops; not permitted):\n");
            regressions.forEach(r -> sb.append(r).append('\n'));
            sb.append('\n');
        }
        if (!stale.isEmpty()) {
            sb.append("Stale baseline entries (the loop was rewritten but the CSV was not updated):\n");
            stale.forEach(r -> sb.append(r).append('\n'));
        }
        fail(sb.toString());
    }

    @Test
    void longMaskedParameterListStillDetectsRecursion() {
        String source = """
                class A {
                    Future<Void> loop(/* %s */ int n) {
                        return step(n).compose(v -> loop(n + 1));
                    }
                }
                """.formatted("x".repeat(32_000));
        assertEquals(Map.of("loop", 1), selfCallsInCombinators(source));
    }

    /** The detector finds the shape, and leaves a self-call from a plain callback alone. */
    @Test
    void theDetectorFindsASelfCallInsideACombinatorOnly() {
        String recursive = """
                class A {
                    Future<Void> loop(int n) {
                        return step(n).compose(again -> again ? loop(n + 1) : Future.succeededFuture());
                    }
                    Future<Void> poll(long deadline) {
                        return read().compose(v -> v ? Future.succeededFuture()
                            : vertx.timer(10).compose(t -> this.poll(deadline)));
                    }
                    Future<Void> drain() {
                        return work().eventually(() -> more ? drain() : Future.succeededFuture());
                    }
                }
                """;
        String safe = """
                class B {
                    void next(Promise<Void> done) {
                        step().onSuccess(again -> { if (again) next(done); else done.complete(); })
                              .onFailure(done::fail);
                    }
                    Future<Void> close() {
                        return other.close().compose(v -> delegate.close());
                    }
                    Future<Void> retry(int attempt) {
                        if (attempt > 3) return Future.failedFuture("x");
                        return retry(attempt + 1);
                    }
                }
                """;
        assertEquals(Map.of("loop", 1, "poll", 1, "drain", 1), selfCallsInCombinators(recursive));
        assertEquals(Map.of(), selfCallsInCombinators(safe));
    }

    // ---------------------------------------------------------------------
    // Scan
    // ---------------------------------------------------------------------

    private static Map<String, Integer> scanWorkspace(Path workspaceRoot) throws IOException {
        Map<String, Integer> result = new TreeMap<>();
        try (Stream<Path> modules = Files.list(workspaceRoot)) {
            List<Path> sourceRoots = modules
                    .filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().startsWith("peegeeq-"))
                    .flatMap(p -> Stream.of(
                            p.resolve("src").resolve("main").resolve("java"),
                            p.resolve("src").resolve("test").resolve("java")))
                    .filter(Files::isDirectory)
                    .toList();
            for (Path sourceRoot : sourceRoots) {
                try (Stream<Path> files = Files.walk(sourceRoot)) {
                    files.filter(Files::isRegularFile)
                         .filter(p -> p.getFileName().toString().endsWith(".java"))
                         .filter(p -> !p.toString().replace('\\', '/').contains("/.history/"))
                         .filter(p -> !p.toString().replace('\\', '/').contains("/target/"))
                         .filter(p -> !p.getFileName().toString().equals("RecursiveFutureLoopGuardTest.java"))
                         .forEach(p -> scanFile(workspaceRoot, p, result));
                }
            }
        }
        return result;
    }

    private static void scanFile(Path workspaceRoot, Path file, Map<String, Integer> sink) {
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            // An unreadable file would hide its violations; the scan fails instead.
            throw new UncheckedIOException("Cannot read " + file, e);
        }
        String rel = workspaceRoot.relativize(file).toString().replace('\\', '/');
        selfCallsInCombinators(content).forEach((method, count) -> sink.merge(rel + "|" + method, count, Integer::sum));
    }

    /** For each method of {@code source}, the number of its self-calls inside a nesting combinator. */
    static Map<String, Integer> selfCallsInCombinators(String source) {
        String masked = maskNonCode(source);
        Map<String, Integer> found = new TreeMap<>();
        Matcher header = METHOD_HEADER.matcher(masked);
        while (header.find()) {
            String name = header.group(1);
            if (NOT_METHOD_NAMES.contains(name) || isPrecededByNewOrDot(masked, header.start(1))) {
                continue;
            }
            int bodyStart = header.end() - 1;
            int bodyEnd = matchingBrace(masked, bodyStart);
            Matcher call = Pattern.compile("\\b" + Pattern.quote(name) + "\\s*\\(").matcher(masked);
            call.region(bodyStart + 1, bodyEnd);
            while (call.find()) {
                if (isSelfCall(masked, call.start()) && insideNestingCombinator(masked, bodyStart, call.start())) {
                    found.merge(name, 1, Integer::sum);
                }
            }
        }
        return found;
    }

    /** A call of the method itself: unqualified, or through {@code this.}. */
    private static boolean isSelfCall(String s, int nameStart) {
        int i = nameStart - 1;
        while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
        if (i < 0 || s.charAt(i) != '.') {
            return !precededByWord(s, nameStart, "new");
        }
        int j = i - 1;
        while (j >= 0 && Character.isWhitespace(s.charAt(j))) j--;
        return j >= 3 && s.startsWith("this", j - 3) && (j - 4 < 0 || !Character.isJavaIdentifierPart(s.charAt(j - 4)));
    }

    /** Whether an enclosing open parenthesis, up to the method body, belongs to a nesting combinator. */
    private static boolean insideNestingCombinator(String s, int bodyStart, int position) {
        int depth = 0;
        for (int i = position - 1; i > bodyStart; i--) {
            char c = s.charAt(i);
            if (c == ')') {
                depth++;
            } else if (c == '(') {
                if (depth > 0) {
                    depth--;
                } else {
                    String callee = identifierBefore(s, i);
                    if (NESTING_COMBINATORS.contains(callee) && precededByDot(s, i, callee)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String identifierBefore(String s, int openParen) {
        int end = openParen;
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) end--;
        int start = end;
        while (start > 0 && Character.isJavaIdentifierPart(s.charAt(start - 1))) start--;
        return s.substring(start, end);
    }

    private static boolean precededByDot(String s, int openParen, String callee) {
        int i = openParen;
        while (i > 0 && Character.isWhitespace(s.charAt(i - 1))) i--;
        i -= callee.length();
        while (i > 0 && Character.isWhitespace(s.charAt(i - 1))) i--;
        // A generic call such as .<Void>compose( has '>' before the name.
        if (i > 0 && s.charAt(i - 1) == '>') {
            int lt = s.lastIndexOf('<', i - 1);
            i = lt;
            while (i > 0 && Character.isWhitespace(s.charAt(i - 1))) i--;
        }
        return i > 0 && s.charAt(i - 1) == '.';
    }

    private static boolean isPrecededByNewOrDot(String s, int nameStart) {
        int i = nameStart - 1;
        while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
        return (i >= 0 && s.charAt(i) == '.') || precededByWord(s, nameStart, "new");
    }

    private static boolean precededByWord(String s, int position, String word) {
        int i = position - 1;
        while (i >= 0 && Character.isWhitespace(s.charAt(i))) i--;
        int end = i + 1;
        while (i >= 0 && Character.isJavaIdentifierPart(s.charAt(i))) i--;
        return s.substring(i + 1, end).equals(word);
    }

    private static int matchingBrace(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return i;
        }
        return s.length() - 1;
    }

    // ---------------------------------------------------------------------
    // Baseline
    // ---------------------------------------------------------------------

    private static Map<String, Integer> loadBaseline() throws IOException {
        Map<String, Integer> baseline = new TreeMap<>();
        try (var in = RecursiveFutureLoopGuardTest.class.getResourceAsStream(BASELINE_RESOURCE)) {
            if (in == null) {
                throw new IOException("Baseline resource not found on classpath: " + BASELINE_RESOURCE);
            }
            String csv = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            for (String line : csv.split("\\r?\\n")) {
                if (line.isBlank() || line.startsWith("#") || line.startsWith("path,")) continue;
                String[] parts = line.split(",");
                if (parts.length != 3) {
                    throw new IOException("Malformed baseline line: '" + line + "'");
                }
                try {
                    baseline.put(parts[0].trim() + "|" + parts[1].trim(), Integer.parseInt(parts[2].trim()));
                } catch (NumberFormatException nfe) {
                    throw new IOException("Malformed baseline count on line: '" + line + "'");
                }
            }
        }
        return baseline;
    }

    // ---------------------------------------------------------------------
    // Workspace root discovery (same approach as VertxAsyncForbiddenPatternsGuardTest)
    // ---------------------------------------------------------------------

    private static Path locateWorkspaceRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        Path candidate = cwd;
        for (int i = 0; i < 6; i++) {
            if (Files.isDirectory(candidate.resolve("peegeeq-test-support"))
                    && Files.isRegularFile(candidate.resolve("pom.xml"))) {
                return candidate;
            }
            Path parent = candidate.getParent();
            if (parent == null) break;
            candidate = parent;
        }
        throw new IllegalStateException("Could not locate workspace root from " + cwd);
    }

    // ---------------------------------------------------------------------
    // Comment / string literal masking (length-preserving). Mirrors the helper in
    // VertxAsyncForbiddenPatternsGuardTest so behaviour is consistent across guards.
    // ---------------------------------------------------------------------

    private static String maskNonCode(String content) {
        char[] out = content.toCharArray();
        int i = 0;
        int n = content.length();
        while (i < n) {
            char c = content.charAt(i);
            if (c == '/' && i + 1 < n) {
                char next = content.charAt(i + 1);
                if (next == '/') {
                    int end = skipLineComment(content, i);
                    for (int k = i; k <= end && k < n; k++) {
                        if (out[k] != '\n' && out[k] != '\r') out[k] = ' ';
                    }
                    i = end + 1;
                    continue;
                }
                if (next == '*') {
                    int end = skipBlockComment(content, i);
                    for (int k = i; k <= end && k < n; k++) {
                        if (out[k] != '\n' && out[k] != '\r') out[k] = ' ';
                    }
                    i = end + 1;
                    continue;
                }
            }
            if (c == '"' || c == '\'') {
                int end = skipStringLiteral(content, i);
                for (int k = i; k <= end && k < n; k++) {
                    if (out[k] != '\n' && out[k] != '\r') out[k] = ' ';
                }
                i = end + 1;
                continue;
            }
            i++;
        }
        return new String(out);
    }

    private static int skipStringLiteral(String s, int i) {
        char quote = s.charAt(i);
        if (quote == '"' && i + 2 < s.length()
                && s.charAt(i + 1) == '"' && s.charAt(i + 2) == '"') {
            int j = i + 3;
            while (j + 2 < s.length()) {
                if (s.charAt(j) == '"' && s.charAt(j + 1) == '"' && s.charAt(j + 2) == '"') {
                    return j + 2;
                }
                j++;
            }
            return s.length() - 1;
        }
        int j = i + 1;
        while (j < s.length()) {
            char c = s.charAt(j);
            if (c == '\\') { j += 2; continue; }
            if (c == quote) return j;
            if (c == '\n') return j;
            j++;
        }
        return s.length() - 1;
    }

    private static int skipLineComment(String s, int i) {
        int j = i;
        while (j < s.length() && s.charAt(j) != '\n') j++;
        return j;
    }

    private static int skipBlockComment(String s, int i) {
        int j = i + 2;
        while (j + 1 < s.length()) {
            if (s.charAt(j) == '*' && s.charAt(j + 1) == '/') return j + 1;
            j++;
        }
        return s.length() - 1;
    }
}
