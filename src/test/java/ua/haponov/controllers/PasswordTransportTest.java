package ua.haponov.controllers;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/** Пароль MS SQL принимается по HTTPS или с самого сервера. */
class PasswordTransportTest {

    @Test
    void onlyTheServerItselfOrHttps() {
        assertThat(safe("127.0.0.1")).isTrue();
        assertThat(safe("0:0:0:0:0:0:0:1")).isTrue();
        assertThat(safe("10.0.0.7")).isFalse();
        assertThat(safe("")).isFalse();

        MockHttpServletRequest ownAddress = request("10.0.0.1");
        ownAddress.setLocalAddr("10.0.0.1");
        assertThat(SetupController.isPasswordSafe(ownAddress)).isTrue();

        MockHttpServletRequest https = request("10.0.0.7");
        https.setSecure(true);
        assertThat(SetupController.isPasswordSafe(https)).isTrue();
    }

    @Test
    void proxyHeadersNeverAddTrust() {
        MockHttpServletRequest remote = request("10.0.0.7");
        remote.addHeader("X-Forwarded-For", "127.0.0.1");
        remote.addHeader("X-Forwarded-Proto", "https");
        assertThat(SetupController.isPasswordSafe(remote)).isFalse();
        for (String header : new String[]{"Forwarded", "X-Forwarded-For", "X-Forwarded-Proto", "Via"}) {
            MockHttpServletRequest local = request("127.0.0.1");
            local.addHeader(header, "10.0.0.7");
            assertThat(SetupController.isPasswordSafe(local)).as(header).isFalse();
        }
    }

    private static boolean safe(String address) {
        return SetupController.isPasswordSafe(request(address));
    }

    private static MockHttpServletRequest request(String address) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(address);
        request.setLocalAddr("192.168.0.1");
        return request;
    }
}
