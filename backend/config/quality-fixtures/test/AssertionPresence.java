package fixtures;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;

/** What UnitTestShouldIncludeAssert reports and what it cannot see. */
class AssertionPresence {

    private MockMvc mvc;

    @Test
    void noAssertion() {
        Math.addExact(2, 2);
    }

    @Test
    void directAssertion() {
        assertThat(Math.addExact(2, 2)).isEqualTo(4);
    }

    @Test
    void assertionInANamedHelper() {
        assertSum(2, 2, 4);
    }

    @Test
    void mockMvcExpectation() throws Exception {
        mvc.perform(get("/")).andExpect(status().isOk());
    }

    /** Passes the rule although it checks nothing about the call: presence is not effectiveness (issue 533). */
    @Test
    void irrelevantAssertion() {
        Math.addExact(2, 2);
        assertThat(true).isTrue();
    }

    /** A known false positive of PMD 7.30.0: it does not look inside a lambda nested in another lambda. */
    @Test
    void assertionInANestedLambda() {
        List.of(1).forEach(outer -> List.of(2).forEach(inner -> assertThat(outer).isLessThan(inner)));
    }

    /** A known false positive: the helper asserts, but its name does not say so. */
    @Test
    void assertionInAnUnrecognizedHelper() {
        sumIs(2, 2, 4);
    }

    private static void assertSum(int left, int right, int expected) {
        assertThat(Math.addExact(left, right)).isEqualTo(expected);
    }

    private static void sumIs(int left, int right, int expected) {
        assertThat(Math.addExact(left, right)).isEqualTo(expected);
    }
}
