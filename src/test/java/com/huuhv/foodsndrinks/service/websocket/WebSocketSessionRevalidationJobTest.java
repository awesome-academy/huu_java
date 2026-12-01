package com.huuhv.foodsndrinks.service.websocket;

import com.huuhv.foodsndrinks.enums.Role;
import com.huuhv.foodsndrinks.repository.projection.UserAccountStatus;
import com.huuhv.foodsndrinks.service.audit.AuditLogService;
import com.huuhv.foodsndrinks.service.security.AccountStatusService;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Job thu hồi kết nối WebSocket: tài khoản bị khoá/đổi role/xoá → đóng + audit; session HTTP kết thúc → đóng; còn hợp lệ
 * → giữ. Một query trạng thái cho mọi kết nối.
 */
class WebSocketSessionRevalidationJobTest {

    private final WebSocketSessionTracker tracker =
            new WebSocketSessionTracker(WebSocketSessionTrackerTest.properties(10), Runnable::run);
    private final WebSocketHandler decorated = tracker.decorate(mock(WebSocketHandler.class));
    private final HttpSessionLookup httpSessionLookup = mock(HttpSessionLookup.class);
    private final AccountStatusService accountStatusService = mock(AccountStatusService.class);
    private final AuditLogService auditLogService = mock(AuditLogService.class);
    private final WebSocketSessionRevalidationJob job =
            new WebSocketSessionRevalidationJob(tracker, httpSessionLookup, accountStatusService, auditLogService);

    private record Status(Boolean getActive, Role getRole) implements UserAccountStatus {
    }

    @Test
    void noOpenSessions_doesNotQueryDatabase() {
        assertThat(job.revalidateOpenSessions()).isZero();
        verifyNoInteractions(accountStatusService);
    }

    @Test
    void validSessions_areKept() throws Exception {
        WebSocketSession alice = open("ws-1", "alice", "ROLE_USER");
        when(httpSessionLookup.findEnded(any())).thenReturn(Set.of());
        when(accountStatusService.findAccountStatuses(anyCollection()))
                .thenReturn(Map.of("alice", new Status(true, Role.ROLE_USER)));

        assertThat(job.revalidateOpenSessions()).isZero();

        verify(alice, never()).close(any(CloseStatus.class));
        verifyNoInteractions(auditLogService);
    }

    @Test
    void lockedDemotedOrDeletedAccounts_areClosedAndAudited_inOneQuery() throws Exception {
        WebSocketSession locked = open("ws-1", "locked", "ROLE_USER");
        WebSocketSession demoted = open("ws-2", "demoted", "ROLE_ADMIN");
        WebSocketSession deleted = open("ws-3", "deleted", "ROLE_USER");
        WebSocketSession ok = open("ws-4", "ok", "ROLE_ADMIN");
        when(httpSessionLookup.findEnded(any())).thenReturn(Set.of());
        when(accountStatusService.findAccountStatuses(anyCollection())).thenReturn(Map.of(
                "locked", new Status(false, Role.ROLE_USER),
                "demoted", new Status(true, Role.ROLE_USER),
                "ok", new Status(true, Role.ROLE_ADMIN)));

        assertThat(job.revalidateOpenSessions()).isEqualTo(3);

        verify(locked).close(WebSocketSessionTracker.REVOKED);
        verify(demoted).close(WebSocketSessionTracker.REVOKED);
        verify(deleted).close(WebSocketSessionTracker.REVOKED);
        verify(ok, never()).close(any(CloseStatus.class));
        verify(auditLogService).webSocketSessionRevoked("locked", AccountStatusService.DISABLED);
        verify(auditLogService).webSocketSessionRevoked("demoted", AccountStatusService.ROLE_CHANGED);
        verify(auditLogService).webSocketSessionRevoked("deleted", AccountStatusService.ACCOUNT_NOT_FOUND);
        verify(accountStatusService, times(1)).findAccountStatuses(anyCollection());
        assertThat(tracker.snapshot()).extracting(WebSocketSessionTracker.TrackedSession::username).containsExactly("ok");
    }

    @Test
    void sessionStore_isAskedOnceForAllOpenSockets() throws Exception {
        WebSocketSession alice = open("ws-1", "alice", "ROLE_USER");
        WebSocketSession bob = open("ws-2", "bob", "ROLE_USER");
        WebSocketSession carol = open("ws-3", "carol", "ROLE_USER");
        when(httpSessionLookup.findEnded(any())).thenReturn(Set.of(bob));
        when(accountStatusService.findAccountStatuses(anyCollection())).thenReturn(Map.of(
                "alice", new Status(true, Role.ROLE_USER), "carol", new Status(true, Role.ROLE_USER)));

        assertThat(job.revalidateOpenSessions()).isEqualTo(1);

        // Một lần hỏi kho session cho cả 3 socket (không phải một findById mỗi socket)
        verify(httpSessionLookup, times(1)).findEnded(argThat(sockets -> sockets.size() == 3
                && sockets.containsAll(List.of(alice, bob, carol))));
        verify(bob).close(WebSocketSessionTracker.REVOKED);
        verify(alice, never()).close(any(CloseStatus.class));
        verify(carol, never()).close(any(CloseStatus.class));
    }

    @Test
    void endedHttpSession_isClosed_withoutAudit() throws Exception {
        // Logout, hết hạn, hoặc bị xoá vì mật khẩu đổi (UserSessionService đã audit lúc xoá)
        WebSocketSession loggedOut = open("ws-1", "alice", "ROLE_USER");
        when(httpSessionLookup.findEnded(any())).thenReturn(Set.of(loggedOut));
        when(accountStatusService.findAccountStatuses(anyCollection()))
                .thenReturn(Map.of("alice", new Status(true, Role.ROLE_USER)));

        assertThat(job.revalidateOpenSessions()).isEqualTo(1);

        verify(loggedOut).close(WebSocketSessionTracker.REVOKED);
        verifyNoInteractions(auditLogService);
    }

    @Test
    void failedClose_isRetriedNextCycle_butAuditedOnlyOnce() throws Exception {
        WebSocketSession locked = open("ws-1", "locked", "ROLE_USER");
        doThrow(new IllegalStateException("TEXT_FULL_WRITING")).doAnswer(closesLikeContainer(locked))
                .when(locked).close(any(CloseStatus.class));
        when(httpSessionLookup.findEnded(any())).thenReturn(Set.of());
        when(accountStatusService.findAccountStatuses(anyCollection()))
                .thenReturn(Map.of("locked", new Status(false, Role.ROLE_USER)));

        job.revalidateOpenSessions();
        assertThat(tracker.snapshot()).singleElement()
                .extracting(WebSocketSessionTracker.TrackedSession::revoked).isEqualTo(true);

        job.revalidateOpenSessions();

        verify(locked, times(2)).close(WebSocketSessionTracker.REVOKED);
        verify(auditLogService, times(1)).webSocketSessionRevoked("locked", AccountStatusService.DISABLED);
        // Chu kỳ 2 chỉ còn socket đã thu hồi → không query DB
        verify(accountStatusService, times(1)).findAccountStatuses(anyCollection());
    }

    @Test
    void socketOfEndedSession_whoseCloseFailed_isClosedAgainNextCycle_withoutAskingAgainWhy() throws Exception {
        // Session HTTP kết thúc ở instance khác (logout, đổi id khi đăng nhập lại): chỉ job này phát hiện được
        WebSocketSession socket = open("ws-1", "alice", "ROLE_USER");
        doThrow(new IllegalStateException("TEXT_FULL_WRITING")).doAnswer(closesLikeContainer(socket))
                .when(socket).close(any(CloseStatus.class));
        when(httpSessionLookup.findEnded(any())).thenReturn(Set.of(socket));
        when(accountStatusService.findAccountStatuses(anyCollection()))
                .thenReturn(Map.of("alice", new Status(true, Role.ROLE_USER)));

        assertThat(job.revalidateOpenSessions()).isEqualTo(1);
        assertThat(tracker.snapshot()).singleElement()
                .extracting(WebSocketSessionTracker.TrackedSession::revoked).isEqualTo(true);

        assertThat(job.revalidateOpenSessions()).isEqualTo(1);

        verify(socket, times(2)).close(WebSocketSessionTracker.REVOKED);
        assertThat(tracker.snapshot()).isEmpty();
        // Chu kỳ 2 chỉ còn socket đã thu hồi → không hỏi lại kho session, không query DB, không audit
        verify(httpSessionLookup, times(1)).findEnded(any());
        verify(accountStatusService, times(1)).findAccountStatuses(anyCollection());
        verifyNoInteractions(auditLogService);
    }

    @Test
    void socketWhoseResyncCloseFailed_isClosedForResyncByJob_withoutAudit() throws Exception {
        WebSocketSession socket = open("ws-1", "alice", "ROLE_USER");
        WebSocketSession other = open("ws-2", "bob", "ROLE_USER");
        doThrow(new IllegalStateException("TEXT_FULL_WRITING")).doAnswer(closesLikeContainer(socket))
                .when(socket).close(any(CloseStatus.class));
        tracker.onRealtimeSubscriptionRestored(new RealtimeSubscriptionRestoredEvent("order.placed"));
        when(httpSessionLookup.findEnded(any())).thenReturn(Set.of());
        when(accountStatusService.findAccountStatuses(anyCollection())).thenReturn(Map.of(
                "alice", new Status(true, Role.ROLE_USER)));

        assertThat(job.revalidateOpenSessions()).isEqualTo(1);

        verify(socket, times(2)).close(WebSocketSessionTracker.RESYNC);
        verify(socket, never()).close(WebSocketSessionTracker.REVOKED);
        assertThat(tracker.snapshot()).isEmpty();
        verifyNoInteractions(auditLogService);
        // ws-2 đã đóng được ngay lúc sự kiện → job không đụng lại
        verify(other, times(1)).close(any(CloseStatus.class));
    }

    @Test
    void resyncPendingSocketOfLockedAccount_isRevoked_notResynced() throws Exception {
        WebSocketSession socket = open("ws-1", "locked", "ROLE_USER");
        doThrow(new IllegalStateException("TEXT_FULL_WRITING")).doAnswer(closesLikeContainer(socket))
                .when(socket).close(any(CloseStatus.class));
        tracker.onRealtimeSubscriptionRestored(new RealtimeSubscriptionRestoredEvent("order.placed"));
        when(httpSessionLookup.findEnded(any())).thenReturn(Set.of());
        when(accountStatusService.findAccountStatuses(anyCollection()))
                .thenReturn(Map.of("locked", new Status(false, Role.ROLE_USER)));

        assertThat(job.revalidateOpenSessions()).isEqualTo(1);

        verify(socket).close(WebSocketSessionTracker.REVOKED);
        verify(auditLogService).webSocketSessionRevoked("locked", AccountStatusService.DISABLED);
    }

    @Test
    void databaseFailure_keepsSessions_andDoesNotThrow() throws Exception {
        WebSocketSession alice = open("ws-1", "alice", "ROLE_USER");
        when(accountStatusService.findAccountStatuses(anyCollection())).thenThrow(new IllegalStateException("db down"));

        assertThatNoException().isThrownBy(job::revalidate);

        verify(alice, never()).close(any(CloseStatus.class));
        assertThat(tracker.snapshot()).hasSize(1);
    }

    private WebSocketSession open(String id, String username, String role) throws Exception {
        WebSocketSession socket = mock(WebSocketSession.class);
        Map<String, Object> attributes = new HashMap<>(Map.of(HttpSessionLookup.HTTP_SESSION_ID_ATTRIBUTE, "http-" + id));
        when(socket.getId()).thenReturn(id);
        when(socket.getAttributes()).thenReturn(attributes);
        when(socket.getPrincipal()).thenReturn(new TestingAuthenticationToken(username, "n/a", List.of(
                new org.springframework.security.core.authority.SimpleGrantedAuthority(role))));
        when(socket.isOpen()).thenReturn(true);
        doAnswer(closesLikeContainer(socket)).when(socket).close(any(CloseStatus.class));
        decorated.afterConnectionEstablished(socket);
        return socket;
    }

    /** Như container: close() thành công → afterConnectionClosed (tracker gỡ bản ghi ở đó). */
    private Answer<Void> closesLikeContainer(WebSocketSession socket) {
        return invocation -> {
            when(socket.isOpen()).thenReturn(false);
            decorated.afterConnectionClosed(socket, invocation.getArgument(0));
            return null;
        };
    }
}
