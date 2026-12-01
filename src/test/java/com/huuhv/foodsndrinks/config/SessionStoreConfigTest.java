package com.huuhv.foodsndrinks.config;

import com.huuhv.foodsndrinks.repository.HttpSessionStoreRepository;
import com.huuhv.foodsndrinks.config.properties.SessionStoreProperties;
import com.huuhv.foodsndrinks.support.IntegrationTest;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.jdbc.config.annotation.SpringSessionDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kho session HTTP (Spring Session JDBC) trên MySQL thật: pool riêng của kho session KHÔNG thay thế pool chính của app,
 * mọi thao tác session chạy trên pool riêng đó, session đọc lại được nguyên vẹn (kể cả {@code SecurityContext}) và session
 * hết hạn bị xoá khỏi DB.
 * <p>
 * Không {@code @Transactional}: kho session tự mở transaction {@code REQUIRES_NEW} trên pool của nó; test tự xoá session
 * nó tạo.
 */
@IntegrationTest
class SessionStoreConfigTest {

    @Autowired private DataSource primaryDataSource;
    @Autowired @SpringSessionDataSource private DataSource sessionDataSource;
    @Autowired @Qualifier(SessionStoreConfig.TRANSACTION_OPERATIONS_BEAN) private TransactionOperations sessionTransactions;
    @Autowired private JdbcIndexedSessionRepository sessionRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ApplicationContext context;
    @Autowired private Environment environment;
    @Autowired private HttpSessionStoreRepository httpSessionStoreRepository;

    @Test
    void sessionPool_isASecondPool_andTheAutoConfiguredPrimaryPoolIsStillThere() throws Exception {
        HikariDataSource primary = primaryDataSource.unwrap(HikariDataSource.class);
        HikariDataSource session = sessionDataSource.unwrap(HikariDataSource.class);

        // Bean defaultCandidate=false: DataSource auto-config của Boot không lùi lại, inject không qualifier vẫn là pool chính
        assertThat(primary).isNotSameAs(session);
        assertThat(primary.getPoolName()).isNotEqualTo(SessionStoreProperties.POOL_NAME);
        assertThat(primary.getMaximumPoolSize())
                .isEqualTo(environment.getRequiredProperty("spring.datasource.hikari.maximum-pool-size", Integer.class));
        assertThat(jdbcTemplate.getDataSource()).isSameAs(primaryDataSource);

        assertThat(session.getPoolName()).isEqualTo(SessionStoreProperties.POOL_NAME);
        assertThat(session.getMaximumPoolSize())
                .isEqualTo(environment.getRequiredProperty("app.session.pool-size", Integer.class));
        // Cùng database với pool chính (bảng SPRING_SESSION do Flyway của pool chính tạo)
        assertThat(session.getJdbcUrl()).isEqualTo(primary.getJdbcUrl());
        assertThat(session.getUsername()).isEqualTo(primary.getUsername());
    }

    @Test
    void appStillHasExactlyOneTransactionManager_soTransactionalKeepsUsingJpa() {
        // DataSourceTransactionManager của kho session cố ý không phải bean
        assertThat(context.getBeansOfType(PlatformTransactionManager.class)).hasSize(1).containsValue(transactionManager);
        assertThat(context.getBeanNamesForType(DataSource.class)).hasSize(2);
    }

    @Test
    void sessionRepository_readsAndWritesThroughTheSessionPool_inItsOwnTransactions() {
        JdbcTemplate sessionJdbc = (JdbcTemplate) ReflectionTestUtils.getField(sessionRepository, "jdbcOperations");
        Object transactions = ReflectionTestUtils.getField(sessionRepository, "transactionOperations");

        assertThat(sessionJdbc).isNotNull();
        assertThat(sessionJdbc.getDataSource()).isSameAs(sessionDataSource);
        // Không phải TransactionTemplate dựng trên JpaTransactionManager của app (sẽ lấy connection của pool chính)
        assertThat(transactions).isSameAs(sessionTransactions);
        assertThat(((TransactionTemplate) sessionTransactions).getTransactionManager()).isNotSameAs(transactionManager);
    }

    @Test
    void session_withSecurityContext_isReadBackIntact_andIndexedByPrincipalName() {
        User principal = new User("alice", "", AuthorityUtils.createAuthorityList("ROLE_USER"));
        SecurityContext securityContext = new SecurityContextImpl(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities()));

        String id = create(sessionRepository, Duration.ofMinutes(30), Instant.now(), session -> {
            session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, securityContext);
        });
        try {
            Session restored = sessionRepository.findById(id);

            assertThat(restored).isNotNull();
            SecurityContext restoredContext =
                    restored.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            assertThat(restoredContext.getAuthentication().getName()).isEqualTo("alice");
            assertThat(restored.getMaxInactiveInterval()).isEqualTo(Duration.ofMinutes(30));
            // Đổi mật khẩu tìm session theo tên user (UserSessionService): index PRINCIPAL_NAME lấy từ SecurityContext
            assertThat(sessionRepository.findByPrincipalName("alice")).containsKey(id);
        } finally {
            sessionRepository.deleteById(id);
        }
        assertThat(rowsOf(id)).isZero();
    }

    @Test
    void concurrentRequestsOfOneSession_addingTheSameAttribute_doNotFailOnTheDuplicateKey() {
        // Bấm "Lưu" hai lần: hai request nạp cùng session (chưa có flash), cùng thêm flash rồi cùng lưu
        String id = create(sessionRepository, Duration.ofMinutes(30), Instant.now(),
                session -> session.setAttribute("marker", "live"));
        try {
            Session first = sessionRepository.findById(id);
            Session second = sessionRepository.findById(id);
            first.setAttribute("flash", "first");
            second.setAttribute("flash", "second");

            save(sessionRepository, first);
            save(sessionRepository, second);   // INSERT thường: DuplicateKeyException

            Session stored = sessionRepository.findById(id);
            assertThat(stored.<String>getAttribute("flash")).isEqualTo("second");
        } finally {
            sessionRepository.deleteById(id);
        }
    }

    @Test
    void attributeAddedByARequestOfADeletedSession_isDropped_notAForeignKeyError() {
        // Request đang chạy dở khi session của nó bị xoá (mật khẩu đổi ở thiết bị khác, logout ở tab khác): lúc response
        // commit nó lưu flash message vào dòng session không còn tồn tại
        String id = create(sessionRepository, Duration.ofMinutes(30), Instant.now(),
                session -> session.setAttribute("marker", "live"));
        Session inFlight = sessionRepository.findById(id);
        sessionRepository.deleteById(id);

        inFlight.setAttribute("flash", "saved too late");
        // INSERT ... VALUES (PRIMARY_ID, ...) vi phạm SPRING_SESSION_ATTRIBUTES_FK — Spring Session tự bắt, không ném
        save(sessionRepository, inFlight);

        // Không hồi sinh session, không để lại attribute mồ côi
        Session gone = sessionRepository.findById(id);
        assertThat(gone).isNull();
        assertThat(rowsOf(id)).isZero();
        assertThat(jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM SPRING_SESSION_ATTRIBUTES a
                LEFT JOIN SPRING_SESSION s ON s.PRIMARY_ID = a.SESSION_PRIMARY_ID
                WHERE s.PRIMARY_ID IS NULL
                """, Integer.class)).isZero();
    }

    @SuppressWarnings("unchecked")
    private static <S extends Session> void save(SessionRepository<S> repository, Session session) {
        repository.save((S) session);
    }

    @Test
    void expiredSessions_areDeletedFromTheDatabase_byTheCleanupJob_andLiveOnesAreKept() {
        String expired = create(sessionRepository, Duration.ofMinutes(30), Instant.now().minus(Duration.ofMinutes(31)),
                session -> session.setAttribute("marker", "expired"));
        String live = create(sessionRepository, Duration.ofMinutes(30), Instant.now(),
                session -> session.setAttribute("marker", "live"));
        try {
            assertThat(rowsOf(expired)).isEqualTo(1);

            // Job @Scheduled có sẵn của Spring Session (spring.session.jdbc.cleanup-cron) gọi đúng method này
            sessionRepository.cleanUpExpiredSessions();

            assertThat(rowsOf(expired)).isZero();
            // Attribute của nó cũng mất theo (FK ON DELETE CASCADE)
            assertThat(jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM SPRING_SESSION_ATTRIBUTES a
                    LEFT JOIN SPRING_SESSION s ON s.PRIMARY_ID = a.SESSION_PRIMARY_ID
                    WHERE s.PRIMARY_ID IS NULL
                    """, Integer.class)).isZero();
            assertThat(rowsOf(live)).isEqualTo(1);
        } finally {
            sessionRepository.deleteById(live);
            sessionRepository.deleteById(expired);
        }
    }

    @Test
    void liveSessionIds_areFoundInOneQuery_excludingExpiredAndUnknownIds() {
        // Job thu hồi WebSocket hỏi kho session theo lô (thay vì findById từng socket)
        String expired = create(sessionRepository, Duration.ofMinutes(30), Instant.now().minus(Duration.ofMinutes(31)),
                session -> session.setAttribute("marker", "expired"));
        String live = create(sessionRepository, Duration.ofMinutes(30), Instant.now(),
                session -> session.setAttribute("marker", "live"));
        try {
            assertThat(httpSessionStoreRepository.findLiveSessionIds(
                    List.of(live, expired, "no-such-session", live), Instant.now().toEpochMilli()))
                    .containsExactly(live);
            // Chỉ đọc: không xoá session hết hạn (việc của job dọn dẹp), không gia hạn session còn sống
            assertThat(rowsOf(expired)).isEqualTo(1);
        } finally {
            sessionRepository.deleteById(live);
            sessionRepository.deleteById(expired);
        }
    }

    @Test
    void schemaComesFromFlyway_andTimeoutAndCookieNameAreKept() {
        assertThat(environment.getProperty("spring.session.jdbc.initialize-schema")).isEqualTo("never");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE script LIKE '%create_table_spring_session%'",
                Integer.class)).isEqualTo(1);
        // Hành vi trước khi đổi kho session: hết hạn sau 30 phút, cookie tên JSESSIONID
        assertThat(environment.getProperty("server.servlet.session.timeout", Duration.class))
                .isEqualTo(Duration.ofMinutes(30));
        assertThat(environment.getProperty("server.servlet.session.cookie.name")).isEqualTo("JSESSIONID");
        Session fresh = sessionRepository.createSession();   // chưa save → không ghi gì vào DB
        assertThat(fresh.getMaxInactiveInterval()).isEqualTo(Duration.ofMinutes(30));
    }

    /** Tạo + lưu một session (kiểu session cụ thể của kho là lớp lồng không public → generic). */
    private static <S extends Session> String create(SessionRepository<S> repository, Duration maxInactive,
                                                    Instant lastAccessed, java.util.function.Consumer<Session> setup) {
        S session = repository.createSession();
        session.setMaxInactiveInterval(maxInactive);
        session.setLastAccessedTime(lastAccessed);
        setup.accept(session);
        repository.save(session);
        return session.getId();
    }

    private int rowsOf(String sessionId) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE SESSION_ID = ?", Integer.class,
                sessionId);
    }
}
