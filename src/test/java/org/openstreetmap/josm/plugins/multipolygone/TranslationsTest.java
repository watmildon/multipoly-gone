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
        assertEquals(List.of(), findProblems("fr", po(2, """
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
        assertEquals(List.of(), findProblems("zh_CN", po(1, "")));
        assertEquals(List.of(), findProblems("sr-latin", po(3, "")));
    }

    @Test
    void singleApostrophe_isFound() throws Exception {
        assertOneProblem("apostrophe", findProblems("fr", po(2, """
            msgid "No plan: it is part of {0}"
            msgstr "Fait partie de l'objet {0}"
            """)));
    }

    @Test
    void wrongPlaceholder_isFound() throws Exception {
        assertOneProblem("placeholders", findProblems("de", po(2, """
            msgid "{0} with role"
            msgstr "{1} mit Rolle"
            """)));
        assertOneProblem("placeholders", findProblems("de", po(2, """
            msgid "{0} with role"
            msgstr "{0 mit Rolle"
            """)));
    }

    @Test
    void unfinishedTranslation_isNotChecked() throws Exception {
        assertEquals(List.of(), findProblems("de", po(2, """
            #, fuzzy, java-format
            msgid "{0} with role"
            msgstr "mit Rolle"
            """)));
    }

    @Test
    void fileNameThatJosmDoesNotKnow_isFound() throws Exception {
        for (String name : List.of("zh_Hans", "nb_NO", "sr@latin")) {
            assertOneProblem("never load", findProblems(name, po(1, "")));
        }
    }

    @Test
    void differentPluralForms_areFound() throws Exception {
        assertOneProblem("plural", findProblems("fr", po(3, "")));
    }

    private static void assertOneProblem(String expected, List<String> problems) {
        assertEquals(1, problems.size(), problems::toString);
        assertTrue(problems.get(0).contains(expected), problems::toString);
    }

    private static String po(int pluralForms, String entries) {
        return "msgid \"\"\nmsgstr \"\"\n\"Plural-Forms: nplurals=" + pluralForms + "; plural=0;\\n\"\n\n" + entries;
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
                Matcher m = Pattern.compile("nplurals=(\\d+)").matcher(entry.texts.get("msgstr"));
                int expected = countPluralForms(language);
                if (!m.find() || Integer.parseInt(m.group(1)) != expected) {
                    problems.add(name + ".po: JOSM uses " + expected + " plural form(s) for this language");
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

    /** JOSM has its own rules, and ignores those in the file. */
    private static int countPluralForms(String language) throws ReflectiveOperationException {
        Field languages = I18n.class.getDeclaredField("languages");
        Field mode = I18n.class.getDeclaredField("pluralMode");
        Method pluralEval = I18n.class.getDeclaredMethod("pluralEval", long.class);
        Stream.of(languages, mode, pluralEval).forEach(o -> o.setAccessible(true));
        Object before = mode.get(null);
        try {
            mode.set(null, ((Map<?, ?>) languages.get(null)).get(language));
            int max = 0;
            for (long n : IntStream.range(0, 200).asLongStream().toArray()) {
                max = Math.max(max, (int) pluralEval.invoke(null, n));
            }
            return max + 1;
        } finally {
            mode.set(null, before);
        }
    }
}
