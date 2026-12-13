// Generated/modified by AI opencode, used model google/claude-sonnet-5-5
package sk.innovaite.orbit.agents;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.ScriptableObject;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsScriptSandboxTest {

    private JsScriptSandbox sandbox;

    @BeforeEach
    void setUp() {
        sandbox = new JsScriptSandbox(500, 2, 2);
    }

    @AfterEach
    void tearDown() {
        sandbox.shutdown();
    }

    private Object eval(String src) throws Exception {
        return sandbox.execute((cx, scope) -> Context.jsToJava(
                cx.evaluateString(scope, src, "t", 1, null), Object.class));
    }

    @Test
    void injectedVariablesAndPlainJsWork() throws Exception {
        Object r = sandbox.execute((cx, scope) -> {
            ScriptableObject.putProperty(scope, "windowFrom", "abc");
            return Context.toString(cx.evaluateString(scope,
                    "JSON.parse('{\"a\":[1,2,3]}').a.length + windowFrom", "t", 1, null));
        });
        assertEquals("3abc", r);
    }

    @Test
    void javaBridgeIsUnavailable() throws Exception {
        assertEquals("undefined", eval("typeof Packages"));
        assertEquals("undefined", eval("typeof java"));
        assertEquals("undefined", eval("typeof JavaAdapter"));
        // Property access on the (undefined) bridge root fails -> denied
        assertThatThrownBy(() -> eval("typeof Packages.java.lang.Runtime"))
                .isInstanceOf(Exception.class);
    }

    @Test
    void javaClassAccessIsDenied() {
        assertThatThrownBy(() -> eval("java.lang.Runtime.getRuntime()"))
                .isInstanceOf(Exception.class);
        assertThatThrownBy(() -> eval("Packages.java.lang.Runtime.getRuntime()"))
                .isInstanceOf(Exception.class);
    }

    @Test
    void infiniteLoopTimesOut() {
        long start = System.currentTimeMillis();
        assertThatThrownBy(() -> eval("while(true){}"))
                .isInstanceOf(JsScriptSandbox.ScriptTimeoutException.class)
                .hasMessageContaining("timed out");
        assertTrue(System.currentTimeMillis() - start < 3_000);
    }

    @Test
    void infiniteLoopCannotBeSwallowedByTryCatch() {
        assertThatThrownBy(() -> eval("while(true){ try { for(;;){} } catch(e) {} }"))
                .isInstanceOf(JsScriptSandbox.ScriptTimeoutException.class)
                .hasMessageContaining("timed out");
    }

    @Test
    void poolRecoversAfterTimeouts() throws Exception {
        for (int i = 0; i < 6; i++) {
            assertThatThrownBy(() -> eval("for(;;){}"))
                    .isInstanceOf(JsScriptSandbox.ScriptTimeoutException.class)
                    .hasMessageContaining("timed out");
        }
        assertEquals(2, ((Number) eval("1+1")).intValue());
    }
}
