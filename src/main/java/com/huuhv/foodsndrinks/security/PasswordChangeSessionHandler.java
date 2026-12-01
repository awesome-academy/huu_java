package com.huuhv.foodsndrinks.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.web.authentication.rememberme.AbstractRememberMeServices;
import org.springframework.stereotype.Component;
import org.springframework.web.util.WebUtils;

/**
 * Sau khi user TỰ đổi mật khẩu: giữ lại đúng session vừa đổi (mọi session khác của tài khoản đã bị xoá khỏi kho trong
 * transaction đổi mật khẩu — {@code service.security.UserSessionService}).
 * <p>
 * Gọi SAU khi {@code UserService.updateProfile} trả về: đổi session id (id cũ có thể đã lộ, đây là lý do thường gặp của
 * việc đổi mật khẩu) và cấp lại cookie remember-me (chữ ký của nó chứa hash mật khẩu cũ). Không đổi id TRƯỚC đó: Spring
 * Session chỉ ghi id mới vào kho lúc response commit, nên lúc xoá session theo tên user kho vẫn giữ id cũ — id cũ mới là
 * id cần giữ lại.
 * <p>
 * Admin đặt lại mật khẩu thì không gọi lớp này: mọi session của tài khoản đó đều bị xoá.
 */
@Component
@RequiredArgsConstructor
public class PasswordChangeSessionHandler {

    private final AuditingRememberMeServices rememberMeServices;
    private final CustomUserDetailsService userDetailsService;

    /**
     * @param username {@code Principal#getName()} của session hiện tại
     */
    public void renewCurrentSession(HttpServletRequest request, HttpServletResponse response, String username) {
        if (request.getSession(false) != null) {
            request.changeSessionId();
        }
        if (WebUtils.getCookie(request, AbstractRememberMeServices.SPRING_SECURITY_REMEMBER_ME_COOKIE_KEY) != null) {
            rememberMeServices.reissueCookie(request, response, userDetailsService.loadUserByUsername(username));
        }
    }
}
