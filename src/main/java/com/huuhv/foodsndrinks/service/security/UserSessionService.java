package com.huuhv.foodsndrinks.service.security;

import com.huuhv.foodsndrinks.service.audit.AuditLogService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.stereotype.Service;

import java.util.Set;

/**
 * Huỷ các session HTTP đang đăng nhập của một tài khoản, ngay trong kho session dùng chung (Spring Session JDBC) — dùng
 * khi mật khẩu được đổi ({@code UserService}): session của người đang giữ mật khẩu cũ không được sống tiếp.
 * <p>
 * Kho session đánh index theo tên principal (cột {@code PRINCIPAL_NAME}, lấy từ {@code Authentication#getName()} lúc
 * lưu session) — là username local với mọi kiểu đăng nhập (form, kể cả bằng email; remember-me; Google/Facebook/X qua
 * {@code local_username}). Session bị xoá ở đây biến mất với MỌI instance: request kế tiếp của nó là khách, socket
 * WebSocket mở từ nó bị {@code WebSocketSessionRevalidationJob} đóng (session HTTP đã kết thúc). Cookie remember-me của
 * các trình duyệt đó cũng hết hiệu lực vì chữ ký chứa hash mật khẩu cũ.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserSessionService {

    private final FindByIndexNameSessionRepository<? extends Session> sessionRepository;
    private final AuditLogService auditLogService;

    /**
     * Xoá mọi session của {@code username} trừ {@code keepSessionId}; ghi audit {@code SESSION_REVOKED} cho mỗi session
     * bị xoá. Lỗi kho session → exception lan ra người gọi (transaction đổi mật khẩu rollback — không bao giờ đổi được
     * mật khẩu mà các session cũ vẫn còn).
     *
     * @param keepSessionId session được giữ lại (session đang tự đổi mật khẩu), {@code null} = xoá tất cả
     * @param reason        lý do ghi vào audit ({@code AccountStatusService#PASSWORD_CHANGED})
     * @return số session đã xoá
     */
    public int revokeSessions(String username, String keepSessionId, String reason) {
        Set<String> ids = sessionRepository.findByPrincipalName(username).keySet();
        int revoked = 0;
        for (String id : ids) {
            if (id.equals(keepSessionId)) {
                continue;
            }
            sessionRepository.deleteById(id);
            auditLogService.sessionRevoked(username, reason);
            revoked++;
        }
        if (revoked > 0) {
            log.info("Revoked {} session(s) of a user after a password change", revoked);
        }
        return revoked;
    }
}
