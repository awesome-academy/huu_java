package com.huuhv.foodsndrinks.service.security;

import com.huuhv.foodsndrinks.service.audit.AuditLogService;
import org.junit.jupiter.api.Test;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.MapSession;
import org.springframework.session.Session;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Xoá session theo tên user khi mật khẩu đổi — kho session thật: {@code SessionRevocationTest}. */
class UserSessionServiceTest {

    @SuppressWarnings("unchecked")
    private final FindByIndexNameSessionRepository<Session> sessionRepository =
            mock(FindByIndexNameSessionRepository.class);
    private final AuditLogService auditLogService = mock(AuditLogService.class);
    private final UserSessionService service = new UserSessionService(sessionRepository, auditLogService);

    private void givenSessions(String... ids) {
        Map<String, Session> sessions = new HashMap<>();
        for (String id : ids) {
            sessions.put(id, new MapSession(id));
        }
        when(sessionRepository.findByPrincipalName("alice")).thenReturn(sessions);
    }

    @Test
    void everySessionExceptTheKeptOne_isDeleted_andAudited() {
        givenSessions("current", "laptop", "phone");

        int revoked = service.revokeSessions("alice", "current", AccountStatusService.PASSWORD_CHANGED);

        assertThat(revoked).isEqualTo(2);
        verify(sessionRepository).deleteById("laptop");
        verify(sessionRepository).deleteById("phone");
        verify(sessionRepository, never()).deleteById("current");
        verify(auditLogService, times(2)).sessionRevoked("alice", AccountStatusService.PASSWORD_CHANGED);
    }

    @Test
    void withoutAKeptSession_everySessionIsDeleted() {
        givenSessions("laptop", "phone");

        assertThat(service.revokeSessions("alice", null, AccountStatusService.PASSWORD_CHANGED)).isEqualTo(2);
        verify(sessionRepository).deleteById("laptop");
        verify(sessionRepository).deleteById("phone");
    }

    @Test
    void storeFailure_propagates_soThePasswordChangeRollsBack() {
        givenSessions("laptop");
        doThrow(new IllegalStateException("db down")).when(sessionRepository).deleteById(anyString());

        assertThatThrownBy(() -> service.revokeSessions("alice", null, AccountStatusService.PASSWORD_CHANGED))
                .isInstanceOf(IllegalStateException.class);
        verify(auditLogService, never()).sessionRevoked(anyString(), anyString());
    }

    // -------------------------------------------------------
    // Đổi mật khẩu: xoá trước commit + xoá lại sau commit
    // -------------------------------------------------------

    /** Chạy như trong transaction của {@code UserService}: trả về callback được đăng ký để gọi sau commit. */
    private TransactionSynchronization revokeInsideTransaction(String keepSessionId) {
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.revokeSessionsOnPasswordChange("alice", keepSessionId);
            return TransactionSynchronizationManager.getSynchronizations().getFirst();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void passwordChange_revokesBeforeCommit_andAgainAfterCommit_forSessionsCreatedInBetween() {
        givenSessions("current", "laptop");

        TransactionSynchronization afterCommit = revokeInsideTransaction("current");

        verify(sessionRepository).deleteById("laptop");
        // Trước commit, request khác vẫn đọc mật khẩu cũ: một lần đăng nhập bằng mật khẩu cũ tạo session "tablet"
        givenSessions("current", "tablet");
        afterCommit.afterCommit();

        verify(sessionRepository).deleteById("tablet");
        verify(sessionRepository, never()).deleteById("current");
        verify(auditLogService, times(2)).sessionRevoked("alice", AccountStatusService.PASSWORD_CHANGED);
    }

    @Test
    void passwordChange_storeFailureAfterCommit_isLogged_notThrown() {
        givenSessions("laptop");
        TransactionSynchronization afterCommit = revokeInsideTransaction(null);
        doThrow(new IllegalStateException("db down")).when(sessionRepository).deleteById(anyString());

        // Mật khẩu đã commit: không còn gì để rollback, ném ra chỉ làm hỏng response của người vừa đổi
        assertThatNoException().isThrownBy(afterCommit::afterCommit);
    }
}
