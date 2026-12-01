package com.huuhv.foodsndrinks.service.security;

import com.huuhv.foodsndrinks.service.audit.AuditLogService;
import org.junit.jupiter.api.Test;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.MapSession;
import org.springframework.session.Session;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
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
}
