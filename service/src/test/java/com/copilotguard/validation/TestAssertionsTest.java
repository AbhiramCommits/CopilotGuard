package com.copilotguard.validation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TestAssertionsTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "assertEquals(1, f());",
                "Assertions.assertThrows(X.class, () -> f());",
                "String url = \"http://x\"; assertTrue(f());",
                "if (f()) { fail(\"no\"); }"
            })
    void findsAssertions(String source) {
        assertThat(TestAssertions.hasAssertion(source)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "f();",
                "// assertEquals(1, f());",
                "/* assertEquals(1,\n f()); */ f();",
                "String s = \"assertEquals(1, 1)\";",
                "import static org.junit.jupiter.api.Assertions.assertEquals;"
            })
    void ignoresCommentsStringsAndImports(String source) {
        assertThat(TestAssertions.hasAssertion(source)).isFalse();
    }
}
