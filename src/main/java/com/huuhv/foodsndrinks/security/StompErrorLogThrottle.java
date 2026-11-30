package com.huuhv.foodsndrinks.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.TimeMeter;

import java.time.Clock;
import java.time.Duration;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Giới hạn số dòng log/audit về frame STOMP lỗi của MỖI user: tối đa {@code maxPerWindow} dòng mỗi {@code window}.
 * <p>
 * Một message WebSocket (≤ 8 KB) chứa được hàng trăm frame STOMP; {@code StompSubProtocolHandler} xử lý tiếp các frame
 * còn lại sau frame lỗi đầu tiên, nên một client đã đăng nhập (đóng kết nối, handshake lại) có thể sinh hàng trăm dòng
 * {@code WEBSOCKET_ACCESS_DENIED} mỗi giây — làm đầy ổ đĩa và chôn các sự kiện thật trong {@code audit.log}. Vượt
 * ngưỡng → không ghi, chỉ đếm; dòng được ghi kế tiếp mang số lần đã bỏ qua để không mất dấu vết.
 * <p>
 * Đếm và khoá do Bucket4j giữ: mỗi khoá một {@link Bucket} trong bộ nhớ ({@code maxPerWindow} token, nạp lại đủ
 * {@code maxPerWindow} token mỗi {@code window} — {@code refillIntervally}); thêm luật (vd. trần theo giờ) = thêm một
 * {@code addLimit}. Số lần bỏ qua là bộ đếm riêng cạnh bucket (Bucket4j không đếm lần bị từ chối).
 * <p>
 * Trạng thái cục bộ từng instance (log cũng ghi theo instance). Số khoá có giới hạn ({@value #MAX_KEYS}, khoá ít dùng bị
 * đẩy ra trước — mất số đếm bỏ qua của khoá đó, chấp nhận được).
 */
final class StompErrorLogThrottle {

    static final int MAX_KEYS = 10_000;

    private final int maxPerWindow;
    private final Duration window;
    private final TimeMeter timeMeter;
    private final Cache<String, Limit> limits;

    StompErrorLogThrottle(int maxPerWindow, Duration window, Clock clock) {
        if (maxPerWindow < 1 || window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("maxPerWindow must be >= 1 and window > 0");
        }
        this.maxPerWindow = maxPerWindow;
        this.window = window;
        this.timeMeter = new ClockTimeMeter(clock);
        this.limits = Caffeine.newBuilder()
                .maximumSize(MAX_KEYS)
                .expireAfterAccess(window.multipliedBy(10))
                .build();
    }

    /**
     * @return rỗng nếu lần này KHÔNG được ghi; ngược lại số lần đã bị bỏ qua kể từ dòng được ghi trước đó của khoá này
     */
    OptionalLong tryAcquire(String key) {
        Limit limit = limits.get(key, k -> new Limit(newBucket()));
        if (!limit.bucket().tryConsume(1)) {
            limit.suppressed().incrementAndGet();
            return OptionalLong.empty();
        }
        return OptionalLong.of(limit.suppressed().getAndSet(0));
    }

    private Bucket newBucket() {
        return Bucket.builder()
                .addLimit(bandwidth -> bandwidth.capacity(maxPerWindow).refillIntervally(maxPerWindow, window))
                .withCustomTimePrecision(timeMeter)
                .build();
    }

    private record Limit(Bucket bucket, AtomicLong suppressed) {
        private Limit(Bucket bucket) {
            this(bucket, new AtomicLong());
        }
    }

    /** Đồng hồ của bucket lấy từ {@link Clock} để test điều khiển được thời gian. */
    private record ClockTimeMeter(Clock clock) implements TimeMeter {
        @Override
        public long currentTimeNanos() {
            return Math.multiplyExact(clock.millis(), 1_000_000L);
        }

        @Override
        public boolean isWallClockBased() {
            return true;
        }
    }
}
