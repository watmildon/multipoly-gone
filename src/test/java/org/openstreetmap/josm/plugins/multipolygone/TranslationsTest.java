package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.openstreetmap.josm.tools.I18n;

/** Checks the translations in src/main/po for mistakes that JOSM would not notice, but the user would. */
class TranslationsTest {

    private static final Path PO = Path.of("src/main/po");
    private static final Pattern TEXT = Pattern.compile("^(msg\\w+(?:\\[\\d+])?)? *\"(.*)\"$");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\d+)");

    /** For languages where JOSM's rules are others than Weblate's: Weblate's form for each of JOSM's. */
    private static final Map<String, int[]> JOSM_PLURALS = Stream.of(System.getProperty("josmPlurals").split(";"))
        .map(s -> s.split("=")).collect(Collectors.toMap(s -> s[0],
            s -> Stream.of(s[1].split(",")).mapToInt(Integer::parseInt).toArray()));

    @Test
    void translations_haveNoMistakes() throws Exception {
        if (!Files.isDirectory(PO)) return;
        List<String> problems = new ArrayList<>();
        try (Stream<Path> files = Files.list(PO)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".po")).sorted().toList()) {
                String name = file.getFileName().toString().replace(".po", "");
                problems.addAll(findProblems(name, Files.readString(file)));
            }
        }
        assertTrue(problems.isEmpty(), () -> String.join("\n", problems));
    }

    @Test
    void correctTranslation_isAccepted() throws Exception {
        assertEquals(List.of(), findProblems("fr", po("n > 1", """
            msgid "No plan: it is part of {0}"
            msgstr "Fait partie de l''objet {0}"

            msgid "{0} ring joined"
            msgid_plural "{0} rings joined"
            msgstr[0] "un anneau"
            msgstr[1] "{0} "
            "anneaux"

            msgid "Gone"
            msgstr ""
            """)));
        assertEquals(List.of(), findProblems("zh_CN", po("0", "")));
        assertEquals(List.of(), findProblems("sr-latin", po(
            "n%10==1 && n%100!=11 ? 0 : n%10>=2 && n%10<=4 && (n%100<10 || n%100>=20) ? 1 : 2", "")));
    }

    @Test
    void singleApostrophe_isFound() throws Exception {
        assertOneProblem("apostrophe", findProblems("fr", po("n > 1", """
            msgid "No plan: it is part of {0}"
            msgstr "Fait partie de l'objet {0}"
            """)));
    }

    @Test
    void wrongPlaceholder_isFound() throws Exception {
        assertOneProblem("placeholders", findProblems("de", po("n != 1", """
            msgid "{0} with role"
            msgstr "{1} mit Rolle"
            """)));
        assertOneProblem("placeholders", findProblems("de", po("n != 1", """
            msgid "{0} with role"
            msgstr "{0 mit Rolle"
            """)));
    }

    @Test
    void unfinishedTranslation_isNotChecked() throws Exception {
        assertEquals(List.of(), findProblems("de", po("n != 1", """
            #, fuzzy, java-format
            msgid "{0} with role"
            msgstr "mit Rolle"
            """)));
    }

    @Test
    void fileNameThatJosmDoesNotKnow_isFound() throws Exception {
        for (String name : List.of("zh_Hans", "nb_NO", "sr@latin")) {
            assertOneProblem("never load", findProblems(name, po("0", "")));
        }
    }

    @Test
    void differentPluralForms_areFound() throws Exception {
        assertOneProblem("plural", findProblems("fr", po("n != 1", "")));
        // As many forms as JOSM has, but in another order
        assertOneProblem("plural", findProblems("de", po("n == 1", "")));
        assertOneProblem("plural", findProblems("sk", po("n == 1 ? 1 : n >= 2 && n <= 4 ? 2 : 0", "")));
    }

    /** With the rules that Weblate has for these languages. The build puts the forms in JOSM's order. */
    @Test
    void convertedPluralForms_areAccepted() throws Exception {
        assertEquals(Set.of("cy", "fa", "sk", "tr"), JOSM_PLURALS.keySet());
        assertEquals(List.of(), findProblems("cy", po(
            "(n==0) ? 0 : (n==1) ? 1 : (n==2) ? 2 : (n==3) ? 3 :(n==6) ? 4 : 5", "")));
        assertEquals(List.of(), findProblems("fa", po("n > 1", "")));
        assertEquals(List.of(), findProblems("sk", po("(n==1) ? 0 : (n>=2 && n<=4) ? 1 : 2", "")));
        assertEquals(List.of(), findProblems("tr", po("n != 1", "")));
    }

    private static void assertOneProblem(String expected, List<String> problems) {
        assertEquals(1, problems.size(), problems::toString);
        assertTrue(problems.get(0).contains(expected), problems::toString);
    }

    private static String po(String pluralRule, String entries) {
        return "msgid \"\"\nmsgstr \"\"\n\"Plural-Forms: nplurals=9; plural=" + pluralRule + ";\\n\"\n\n" + entries;
    }

    /** An entry of a .po file: what stands behind msgid, msgstr[0] and so on. */
    private record Entry(Map<String, String> texts, boolean unfinished) {
        List<String> translations() {
            return texts.entrySet().stream().filter(e -> e.getKey().startsWith("msgstr") && !e.getValue().isEmpty())
                .map(Map.Entry::getValue).toList();
        }
    }

    private static List<Entry> parse(String po) {
        List<Entry> entries = new ArrayList<>();
        for (String block : po.replace("\r", "").split("\n{2,}")) {
            Map<String, String> texts = new LinkedHashMap<>();
            String key = null;
            for (String line : block.split("\n")) {
                Matcher m = TEXT.matcher(line.strip());
                if (!m.matches()) continue;
                key = m.group(1) != null ? m.group(1) : key;
                texts.merge(key, m.group(2).replace("\\\"", "\"").replace("\\n", "\n"), String::concat);
            }
            boolean unfinished = block.lines().anyMatch(line -> line.startsWith("#,") && line.contains("fuzzy"));
            if (texts.containsKey("msgid")) entries.add(new Entry(texts, unfinished));
        }
        return entries;
    }

    private static List<String> findProblems(String name, String po) throws ReflectiveOperationException {
        // JOSM looks for sr-latin.lang if the language is sr@latin
        String language = name.replace('-', '@');
        if (name.contains("@") || !I18n.hasCode(language)) {
            return List.of(name + ".po: JOSM would never load this, it needs another name (such as zh_CN, nb, sr-latin)");
        }
        List<String> problems = new ArrayList<>();
        for (Entry entry : parse(po)) {
            String source = entry.texts.get("msgid");
            if (source.isEmpty()) {
                Matcher m = Pattern.compile("plural=([^;]+);").matcher(entry.texts.get("msgstr"));
                List<Integer> wrong = m.find() ? findWrongPlurals(name, language, m.group(1)) : List.of();
                if (!wrong.isEmpty()) {
                    problems.add(name + ".po: JOSM would use another plural form for " + wrong
                        + ", the language needs an entry in josmPlurals in build.gradle");
                }
                continue;
            }
            if (entry.unfinished) continue;
            boolean isPlural = entry.texts.containsKey("msgid_plural");
            for (String translation : entry.translations()) {
                String where = name + ".po: \"" + translation + "\" ";
                if (translation.replace("''", "").contains("'")) {
                    problems.add(where + "has a single apostrophe, it must be written twice");
                }
                Set<String> wanted = findPlaceholders(source);
                Set<String> found = findPlaceholders(translation);
                // "one ring" is fine for "{0} ring"
                if (!isValid(translation) || (isPlural ? !wanted.containsAll(found) : !wanted.equals(found))) {
                    problems.add(where + "has other placeholders than \"" + source + "\"");
                }
            }
        }
        return problems;
    }

    private static boolean isValid(String message) {
        try {
            new MessageFormat(message);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static Set<String> findPlaceholders(String message) {
        return PLACEHOLDER.matcher(message).results().map(m -> m.group(1)).collect(Collectors.toCollection(TreeSet::new));
    }

    /** The numbers for which JOSM would not use the form that the rule in the file says. */
    private static List<Integer> findWrongPlurals(String name, String language, String rule)
            throws ReflectiveOperationException {
        int[] josm = getJosmPlurals(language);
        int[] order = JOSM_PLURALS.get(name);
        return IntStream.range(0, josm.length)
            .filter(n -> (order == null ? josm[n] : order[josm[n]]) != new PluralRule(rule, n).evaluate())
            .filter(n -> !isKnownToBeWrong(name, n)).boxed().toList();
    }

    /** JOSM does not tell these numbers apart from others, so nothing can be done about them. */
    private static boolean isKnownToBeWrong(String name, int n) {
        return switch (name) {
            case "cy" -> n == 0 || n == 3 || n == 6;
            case "fa" -> n <= 1;
            case "is" -> n > 1 && n % 10 == 1 && n % 100 != 11;
            case "pt" -> n == 0;
            case "tr" -> n == 1;
            default -> false;
        };
    }

    /** The forms that JOSM uses for the numbers from 0. It has its own rules, and ignores those in the file. */
    private static int[] getJosmPlurals(String language) throws ReflectiveOperationException {
        Field languages = I18n.class.getDeclaredField("languages");
        Field mode = I18n.class.getDeclaredField("pluralMode");
        Method pluralEval = I18n.class.getDeclaredMethod("pluralEval", long.class);
        Stream.of(languages, mode, pluralEval).forEach(o -> o.setAccessible(true));
        Object before = mode.get(null);
        try {
            mode.set(null, ((Map<?, ?>) languages.get(null)).get(language));
            int[] forms = new int[1000];
            for (int n = 0; n < forms.length; n++) {
                forms[n] = (int) pluralEval.invoke(null, (long) n);
            }
            return forms;
        } finally {
            mode.set(null, before);
        }
    }

    /** Works out a plural rule of a .po file, such as "n==1 ? 0 : n%10>=2 ? 1 : 2", for a number. */
    private static final class PluralRule {
        private static final List<Set<String>> OPERATORS = List.of(
            Set.of("||"), Set.of("&&"), Set.of("==", "!="), Set.of("<", ">", "<=", ">="), Set.of("%"));

        private final List<String> tokens;
        private final int n;
        private int next;

        PluralRule(String rule, int n) {
            tokens = Pattern.compile("\\d+|[|&=!<>]{2}|<=|>=|\\S").matcher(rule).results().map(MatchResult::group).toList();
            this.n = n;
        }

        int evaluate() {
            int value = readChoice();
            if (next < tokens.size()) throw new IllegalArgumentException("Cannot read plural rule " + tokens);
            return value;
        }

        private boolean skip(String token) {
            boolean found = next < tokens.size() && tokens.get(next).equals(token);
            if (found) next++;
            return found;
        }

        private int readChoice() {
            int condition = readOperation(0);
            if (!skip("?")) return condition;
            int yes = readChoice();
            if (!skip(":")) throw new IllegalArgumentException("Cannot read plural rule " + tokens);
            int no = readChoice();
            return condition != 0 ? yes : no;
        }

        private int readOperation(int level) {
            if (level == OPERATORS.size()) return readValue();
            int left = readOperation(level + 1);
            while (next < tokens.size() && OPERATORS.get(level).contains(tokens.get(next))) {
                String operator = tokens.get(next++);
                int right = readOperation(level + 1);
                left = switch (operator) {
                    case "%" -> left % right;
                    case "||" -> toInt(left != 0 || right != 0);
                    case "&&" -> toInt(left != 0 && right != 0);
                    case "==" -> toInt(left == right);
                    case "!=" -> toInt(left != right);
                    case "<" -> toInt(left < right);
                    case ">" -> toInt(left > right);
                    case "<=" -> toInt(left <= right);
                    default -> toInt(left >= right);
                };
            }
            return left;
        }

        private int readValue() {
            if (skip("(")) {
                int value = readChoice();
                if (!skip(")")) throw new IllegalArgumentException("Cannot read plural rule " + tokens);
                return value;
            }
            return skip("n") ? n : Integer.parseInt(tokens.get(next++));
        }

        private static int toInt(boolean value) {
            return value ? 1 : 0;
        }
    }
}
