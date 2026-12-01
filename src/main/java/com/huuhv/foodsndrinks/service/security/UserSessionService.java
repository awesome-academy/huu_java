package com.huuhv.foodsndrinks.service.security;

import com.huuhv.foodsndrinks.service.audit.AuditLogService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
     * Mật khẩu của {@code username} vừa được đổi trong transaction của người gọi (chưa commit): xoá mọi session của tài
     * khoản trừ {@code keepSessionId}, HAI lần.
     * <ol>
     *   <li>Ngay bây giờ, trong transaction đổi mật khẩu — lỗi kho session → exception → mật khẩu không đổi (không bao giờ
     *       có mật khẩu mới mà session cũ còn sống).</li>
     *   <li>Một lần nữa SAU commit: tới lúc commit, mọi request khác vẫn đọc mật khẩu (và hash trong chữ ký cookie
     *       remember-me) CŨ, nên đăng nhập form/remember-me trong khoảng giữa lần xoá đầu và commit vẫn tạo được session
     *       mới bằng mật khẩu cũ. Lần này lỗi thì chỉ ghi ERROR (mật khẩu đã commit, không còn gì để rollback).</li>
     * </ol>
     * Khoảng hở còn lại: lần đăng nhập đã so khớp mật khẩu cũ trước commit nhưng tới SAU lần xoá thứ hai mới lưu session
     * (session được lưu lúc response commit) — cỡ thời gian render một response.
     *
     * @param keepSessionId session đang thực hiện việc đổi (giữ lại), {@code null} = xoá tất cả
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void revokeSessionsOnPasswordChange(String username, String keepSessionId) {
        revokeSessions(username, keepSessionId, AccountStatusService.PASSWORD_CHANGED);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    revokeSessions(username, keepSessionId, AccountStatusService.PASSWORD_CHANGED);
                } catch (RuntimeException ex) {
                    log.error("Could not revoke sessions created during a password change", ex);
                }
            }
        });
    }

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
