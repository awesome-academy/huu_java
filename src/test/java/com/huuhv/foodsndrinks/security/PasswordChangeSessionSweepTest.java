package com.huuhv.foodsndrinks.security;

import com.huuhv.foodsndrinks.dto.request.UserEditReqDto;
import com.huuhv.foodsndrinks.entity.User;
import com.huuhv.foodsndrinks.enums.Role;
import com.huuhv.foodsndrinks.repository.UserRepository;
import com.huuhv.foodsndrinks.service.UserService;
import com.huuhv.foodsndrinks.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Đổi mật khẩu xoá session HAI lần ({@code UserSessionService#revokeSessionsOnPasswordChange}): tới lúc transaction đổi
 * mật khẩu commit, request khác vẫn đọc mật khẩu cũ, nên một lần đăng nhập bằng mật khẩu cũ có thể tạo session SAU lần
 * xoá đầu — lần xoá sau commit dọn nó.
 * <p>
 * Không {@code @Transactional}: cần commit thật để callback sau commit chạy; test tự xoá user + session nó tạo. "Đăng
 * nhập" = lưu một session mang tên principal, đúng thứ Spring Session ghi khi lưu session đã xác thực.
 */
@IntegrationTest
class PasswordChangeSessionSweepTest {

    @Autowired private UserRepository userRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private UserService userService;
    @Autowired private JdbcIndexedSessionRepository sessionRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    void sessionCreatedWithTheOldPasswordBeforeCommit_isRevokedRightAfterCommit() {
        String username = "pwdsweep" + ThreadLocalRandom.current().nextInt(1_000_000);
        User user = userRepository.save(User.builder()
                .username(username)
                .email(username + "@example.com")
                .password(passwordEncoder.encode("pwdsweep-old-123"))
                .fullName("Password Sweep")
                .role(Role.ROLE_USER)
                .isActive(true)
                .build());
        try {
            String before = loggedInSession(sessionRepository, username);
            UserEditReqDto reset = userService.getUserForEdit(user.getId());
            reset.setPhone("09" + ThreadLocalRandom.current().nextInt(10_000_000, 100_000_000));
            reset.setNewPassword("pwdsweep-new-456");
            AtomicReference<String> late = new AtomicReference<>();

            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                assertThat(userService.updateUser(user.getId(), reset, null)).isTrue();
                assertThat(find(before)).as("revoked before commit").isNull();
                // Đăng nhập bằng mật khẩu cũ hoàn tất trước khi mật khẩu mới commit
                late.set(loggedInSession(sessionRepository, username));
                assertThat(find(late.get())).isNotNull();
            });

            assertThat(find(late.get())).as("revoked after commit").isNull();
        } finally {
            sessionRepository.findByPrincipalName(username).keySet().forEach(sessionRepository::deleteById);
            userRepository.deleteById(user.getId());
        }
    }

    private Session find(String id) {
        return sessionRepository.findById(id);
    }

    /** Session đã đăng nhập của {@code username} (cột PRINCIPAL_NAME) trong kho. */
    private static <S extends Session> String loggedInSession(SessionRepository<S> repository, String username) {
        S session = repository.createSession();
        session.setAttribute(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME, username);
        repository.save(session);
        return session.getId();
    }
}
