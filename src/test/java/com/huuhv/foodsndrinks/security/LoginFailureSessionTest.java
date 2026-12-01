package com.huuhv.foodsndrinks.security;

import com.huuhv.foodsndrinks.entity.User;
import com.huuhv.foodsndrinks.enums.Role;
import com.huuhv.foodsndrinks.repository.UserRepository;
import com.huuhv.foodsndrinks.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.WebAttributes;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;

/**
 * Đăng nhập form sai không để lại exception trong session: exception của {@code ProviderManager} giữ request đăng nhập
 * kèm mật khẩu đã gõ, và session nằm trong DB (Spring Session JDBC). Failure handler chỉ redirect
 * ({@code SecurityConfig.formLoginFailureHandler}); nhánh {@code /login?locked=true}: {@code LoginThrottlingTest}.
 */
@IntegrationTest
@AutoConfigureMockMvc
@Transactional // rollback: mọi test class dùng chung MySQL của Testcontainers
class LoginFailureSessionTest {

    private static final String PASSWORD = "loginfailure123";
    private static final String TYPED_WRONG_PASSWORD = "my-other-site-password";

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private SessionRepository<? extends Session> sessionRepository;

    @Test
    void failedFormLogin_doesNotStoreTheExceptionInTheSession_evenAfterASuccessfulLogin() throws Exception {
        userRepository.saveAndFlush(User.builder()
                .username("loginfailure")
                .email("loginfailure@example.com")
                .password(passwordEncoder.encode(PASSWORD))
                .fullName("Login Failure")
                .role(Role.ROLE_USER)
                .isActive(true)
                .build());
        // Trang /login tạo session (token CSRF) — lần sai sau đó rơi vào session đã có trong kho
        Cookie session = sessionCookie(mockMvc.perform(get("/login")).andReturn());

        mockMvc.perform(post("/login").cookie(session).with(csrf())
                        .param("username", "loginfailure").param("password", TYPED_WRONG_PASSWORD))
                .andExpect(redirectedUrl("/login?error=true"));

        assertThat(storedSession(session).getAttributeNames()).doesNotContain(WebAttributes.AUTHENTICATION_EXCEPTION);

        MvcResult success = mockMvc.perform(post("/login").cookie(session).with(csrf())
                        .param("username", "loginfailure").param("password", PASSWORD))
                .andExpect(redirectedUrl("/"))
                .andReturn();

        Session loggedIn = storedSession(sessionCookie(success));
        assertThat(loggedIn.getAttributeNames()).doesNotContain(WebAttributes.AUTHENTICATION_EXCEPTION);
    }

    private Session storedSession(Cookie cookie) {
        String id = new String(Base64.getDecoder().decode(cookie.getValue()), StandardCharsets.UTF_8);
        Session stored = sessionRepository.findById(id);
        assertThat(stored).as("session %s in the store", id).isNotNull();
        return stored;
    }

    private static Cookie sessionCookie(MvcResult result) {
        Cookie[] cookies = result.getResponse().getCookies();
        return Arrays.stream(cookies)
                .filter(candidate -> candidate.getName().equals("SESSION") || candidate.getName().equals("JSESSIONID"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Response did not set a session cookie"));
    }
}
