package com.copilotguard.validation;

import java.util.regex.Pattern;

/** Cheap source check: does a test assert anything at all? */
final class TestAssertions {

    private static final Pattern COMMENTS_AND_STRINGS =
            Pattern.compile(
                    "\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])+'"
                            + "|//[^\\n]*|/\\*[\\s\\S]*?\\*/");
    private static final Pattern ASSERTION =
            Pattern.compile("\\b(?:assert\\w*|fail)\\s*(?:<[^>]*>\\s*)?\\(");

    private TestAssertions() {}

    static boolean hasAssertion(String source) {
        return ASSERTION.matcher(COMMENTS_AND_STRINGS.matcher(source).replaceAll(" ")).find();
    }
}
