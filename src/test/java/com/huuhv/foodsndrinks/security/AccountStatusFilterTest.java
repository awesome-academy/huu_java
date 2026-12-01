package com.huuhv.foodsndrinks.security;

import com.huuhv.foodsndrinks.service.audit.AuditLogService;
import com.huuhv.foodsndrinks.service.security.AccountStatusService;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.LogoutHandler;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@link AccountStatusFilter} không cần Spring; kịch bản đầy đủ trên kho session thật: {@code SessionRevocationTest}. */
class AccountStatusFilterTest {

    private final AccountStatusService accountStatusService = mock(AccountStatusService.class);
    private final AuditLogService auditLogService = mock(AuditLogService.class);
    private final LogoutHandler rememberMeServices = mock(LogoutHandler.class);
    private final AccountStatusFilter filter =
            new AccountStatusFilter(accountStatusService, auditLogService, rememberMeServices);

    private final Authentication alice = UsernamePasswordAuthenticationToken.authenticated("alice", null,
            AuthorityUtils.createAuthorityList("ROLE_USER"));
    private final FilterChain chain = mock(FilterChain.class);

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void validSession_isKept() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(alice);
        when(accountStatusService.sessionRevocationReason(eq("alice"), any())).thenReturn(Optional.empty());

        filter.doFilter(new MockHttpServletRequest("GET", "/orders"), new MockHttpServletResponse(), chain);

        verify(auditLogService, never()).sessionRevoked(any(), any());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(alice);
        verify(chain).doFilter(any(), any());
    }

    @Test
    void lockedAccount_isRevoked_andTheRequestContinuesAsGuest() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(alice);
        when(accountStatusService.sessionRevocationReason(eq("alice"), any()))
                .thenReturn(Optional.of(AccountStatusService.DISABLED));
        var request = new MockHttpServletRequest("GET", "/orders");
        var response = new MockHttpServletResponse();

        filter.doFilter(request, response, chain);

        verify(auditLogService).sessionRevoked("alice", AccountStatusService.DISABLED);
        verify(rememberMeServices).logout(request, response, alice);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(chain).doFilter(request, response);
    }

    @Test
    void anonymousRequest_andStaticFiles_areNotChecked() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        filter.doFilter(new MockHttpServletRequest("GET", "/menu"), new MockHttpServletResponse(), chain);

        SecurityContextHolder.getContext().setAuthentication(alice);
        filter.doFilter(new MockHttpServletRequest("GET", "/css/app.css"), new MockHttpServletResponse(), chain);

        verifyNoInteractions(accountStatusService);
    }
}
