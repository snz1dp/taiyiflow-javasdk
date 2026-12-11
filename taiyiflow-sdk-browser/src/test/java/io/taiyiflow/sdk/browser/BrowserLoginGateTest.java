package io.taiyiflow.sdk.browser;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AT-B (decision AT-D7): login-gate URL classification matrix, mirroring Electron
 * isLoginRedirectUrl priority order (ticket skip → declared patterns → ssoLoginUrl → heuristics).
 */
class BrowserLoginGateTest {

    @Test
    void ticketParameterSkipsTheSsoLoginFlowItself() {
        // 反证：SSO 登录流程本身（一次性 ticket）绝不能被判为登录门，否则会误伤恢复回跳。
        assertFalse(BrowserLoginGate.isLoginGate(
                "https://app.example/login?ticket=abc123", List.of(), null));
        assertFalse(BrowserLoginGate.isLoginGate(
                "https://app.example/login?from=x&ticket=abc&next=/home", List.of(), null));
        // ticket 跳过优先于声明 patterns 与 ssoLoginUrl。
        assertFalse(BrowserLoginGate.isLoginGate(
                "https://app.example/sso/auth?ticket=t", List.of("/sso/auth"), null));
        assertFalse(BrowserLoginGate.isLoginGate(
                "https://app.example/sso/auth?ticket=t", List.of(), "https://app.example/sso/auth"));
        // 名字相近但不是 ticket 的参数不享受跳过。
        assertTrue(BrowserLoginGate.isLoginGate(
                "https://app.example/login?ticket_id=abc", List.of(), null));
    }

    @Test
    void declaredPatternsMatchPathAndHashAndDisableFallbackHeuristics() {
        assertTrue(BrowserLoginGate.isLoginGate(
                "https://app.example/sso/auth", List.of("/sso/auth"), null));
        assertTrue(BrowserLoginGate.isLoginGate(
                "https://app.example/app#/auth/sign-in", List.of("/auth/sign-in"), null));
        // 反证：声明 patterns 后兜底启发式关闭——/login-records 业务路径不误伤
        // （Electron 已修复的真实缺陷，AT-D7 备选 B 被否决的原因）。
        assertFalse(BrowserLoginGate.isLoginGate(
                "https://app.example/login-records", List.of("/sso/auth"), null));
        assertFalse(BrowserLoginGate.isLoginGate(
                "https://app.example/login", List.of("/sso/auth"), null));
        // 空白 pattern 被忽略，但非空声明仍然关闭兜底。
        assertFalse(BrowserLoginGate.isLoginGate(
                "https://app.example/login", List.of("  "), null));
    }

    @Test
    void ssoLoginUrlMatchesSameOriginAndPathnameOnly() {
        assertTrue(BrowserLoginGate.isLoginGate(
                "https://app.example/xeai/login?redirect=%2Fhome", List.of(),
                "https://app.example/xeai/login"));
        // 尾斜杠归一化后等价。
        assertTrue(BrowserLoginGate.isLoginGate(
                "https://app.example/xeai/login/", List.of(), "https://app.example/xeai/login"));
        // 不同 origin / 不同 pathname 不命中（随后兜底也不含登录片段）。
        assertFalse(BrowserLoginGate.isLoginGate(
                "https://other.example/xeai/sso-portal", List.of(), "https://app.example/xeai/login"));
        assertFalse(BrowserLoginGate.isLoginGate(
                "https://app.example/xeai/other", List.of(), "https://app.example/xeai/login"));
        // 非法配置忽略，不抛异常（Electron parity）。
        assertFalse(BrowserLoginGate.isLoginGate(
                "https://app.example/dashboard", List.of(), "not a uri ::"));
    }

    @Test
    void fallbackHeuristicsCoverLoginSigninLogoutSegments() {
        assertTrue(BrowserLoginGate.isLoginGate("https://app.example/login", List.of(), null));
        assertTrue(BrowserLoginGate.isLoginGate("https://app.example/SignIn", List.of(), null));
        assertTrue(BrowserLoginGate.isLoginGate("https://app.example/user/logout?next=/", List.of(), null));
        assertFalse(BrowserLoginGate.isLoginGate("https://app.example/dashboard", List.of(), null));
        // 启发式只看 pathname，不看 query。
        assertFalse(BrowserLoginGate.isLoginGate("https://app.example/home?next=/login", List.of(), null));
    }

    @Test
    void blankNonHttpAndMalformedUrlsAreNeverGates() {
        assertFalse(BrowserLoginGate.isLoginGate(null, List.of(), null));
        assertFalse(BrowserLoginGate.isLoginGate("", List.of(), null));
        assertFalse(BrowserLoginGate.isLoginGate("about:blank", List.of(), null));
        assertFalse(BrowserLoginGate.isLoginGate("file:///login", List.of(), null));
        assertFalse(BrowserLoginGate.isLoginGate("not a uri ::", List.of(), null));
    }
}