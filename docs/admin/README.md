# 🛠 Admin — Trang Quản Trị (SSR)

Trang quản trị hệ thống, render phía server bằng Thymeleaf + Bootstrap 5. Toàn bộ đường dẫn `/admin/**` yêu cầu **`ROLE_ADMIN`**, đăng nhập bằng form login tại `/login` (session-based, hỗ trợ remember-me 7 ngày).

> Quay lại [README tổng quan](../../README.md) · Xem thêm: [API](../api/README.md) · [Web](../web/README.md)

## Tổng Quan

| Thành phần | Vị trí |
|---|---|
| Controllers | `com.huuhv.foodsndrinks.controller.admin` |
| Templates | `src/main/resources/templates/admin/` (layout: `admin/layout/base.html`, dùng Thymeleaf Layout Dialect) |
| Xử lý lỗi | `AdminExceptionHandler` (`@ControllerAdvice` scoped package admin) + view `error/admin/{404,403,405,409,500}` |
| Model advice | `AdminLayoutModelAdvice` — inject `currentPath` và các enum (categoryTypes, productTypes, orderStatuses, roles, suggestionStatuses) vào mọi view admin; `PendingOrderCountInterceptor` thêm `pendingOrderCount` (badge "đơn chờ xác nhận" ở sidebar) — chỉ khi render view, không chạy cho endpoint JSON/redirect |

## Chức Năng & Routes

### Dashboard — `AdminController`

| Method | Path | Mô tả |
|---|---|---|
| GET | `/admin`, `/admin/dashboard` | Dashboard thống kê tổng quan. Các truy vấn thống kê chạy song song trên pool `dashboard-*` (`DashboardService`); một truy vấn lỗi, quá `app.async.dashboard.timeout` (mặc định 10s) hoặc pool đầy (nhiều admin cùng tải) → 503, trang lỗi admin với thông báo chung |
| GET | `/admin/dashboard/charts` | JSON dữ liệu 3 biểu đồ (`DashboardChartResDto`: doanh thu 6 tháng, số đơn theo trạng thái, top 5 sản phẩm bán chạy theo số lượng — chỉ đơn hoàn thành; kèm `activeOrders` = KPI "Đơn đang xử lý", cập nhật realtime cùng biểu đồ) cho `static/js/admin/dashboard.js` — thay cho script inline (CSP). `ROLE_USER` → 403 |

**Biểu đồ realtime:** `dashboard.js` vẽ 3 biểu đồ (cột doanh thu, doughnut trạng thái + danh sách số đơn, cột ngang top 5 sản phẩm) và tải lại `/admin/dashboard/charts` khi `realtime.js` phát `admin:orders-changed` (mỗi sự kiện đơn hàng) hoặc `admin:realtime-resync` (sau mỗi lần kết nối, kể cả lần đầu — bù sự kiện giữa lúc tải trang và lúc kết nối xong). Server cache dữ liệu biểu đồ trong bộ nhớ mỗi instance (`DashboardChartCache`, `app.dashboard.chart-cache-ttl` = 30s) và xoá ngay khi nhận sự kiện đơn hàng (hoặc khi instance nối lại broker sau sự cố — sự kiện trong lúc mất kết nối bị bỏ), nên nhiều admin cùng mở dashboard chỉ tốn một lần truy vấn mỗi sự kiện. Lần tính chạy trên pool `dashboard-*` với cùng timeout `app.async.dashboard.timeout`: DB chậm, truy vấn lỗi hay pool đầy → `/admin/dashboard/charts` trả 503 (biểu đồ cũ giữ nguyên, hiện thông báo lỗi). Truy vấn badge "đơn chờ xác nhận" lỗi thì trang admin vẫn hiển thị, chỉ ẩn badge (WARN trong log). Các sự kiện liên tiếp được gộp: một lần tải sau 1s + jitter 0–2s, đang tải thì tải thêm đúng 1 lần sau; tab ẩn thì hoãn tới khi hiện lại. Số liệu luôn đọc lại từ DB (không cộng dồn từ sự kiện). Đơn mới (chờ xác nhận) chỉ đổi biểu đồ trạng thái; doanh thu và top sản phẩm chỉ tính đơn hoàn thành nên đổi khi đơn chuyển sang hoàn thành (sự kiện đổi trạng thái — issue #24). Thẻ "Đơn đang xử lý" (Chờ xác nhận + Đang xử lý) cập nhật cùng lần tải lại biểu đồ (đơn mới, đổi trạng thái); các thẻ KPI khác và bảng "Đơn hàng gần đây" không tự cập nhật (tải lại trang).

**Doanh thu quy đổi USD (SOAP client):** khi cấu hình dịch vụ tỷ giá (`SOAP_EXCHANGE_RATE_URL`, xem [docs/soap](../soap/README.md#soap-client--tỷ-giá-trên-dashboard)), thẻ "Doanh thu" hiện thêm giá trị quy đổi (`≈ 1,234.50 USD`), tỷ giá đã dùng và thời điểm lấy. Tỷ giá được một job nền lấy qua SOAP mỗi 10 phút và giữ trong bộ nhớ — tải trang không bao giờ chờ dịch vụ đó. Dịch vụ lỗi hoặc quá thời gian (3 giây) → thẻ ghi "Không lấy được tỷ giá", phần còn lại của dashboard không bị ảnh hưởng. Chưa cấu hình thì thẻ không nhắc tới tỷ giá. Giá trị này được render cùng trang (không cập nhật realtime).

**Thời điểm của đơn = lúc đặt (`ordered_at`):** giỏ hàng là một `Order` có status `CART`, nên `created_at` (và `id`) của đơn là lúc khách *tạo giỏ*, không phải lúc đặt. Biểu đồ doanh thu tính đơn hoàn thành vào **tháng đặt** — cùng câu truy vấn và cùng ranh giới tháng (`[đầu tháng, đầu tháng sau)` theo múi giờ của app) với email báo cáo tháng, nên hai nơi luôn khớp. Bảng "Đơn hàng gần đây", danh sách `/admin/orders` và file export xếp theo thời điểm đặt, mới nhất trước (trùng giờ thì mã đơn lớn hơn trước).

JS của admin nằm ở `static/js/admin/`: `main.js` (hộp xác nhận qua thuộc tính `data-confirm="..."` trên `<form>`/`<button>`, kiểm tra kích thước file qua `data-max-file-size`), `realtime.js` (đơn mới realtime — xem [Thông báo realtime](#thông-báo-realtime-websocket--stomp)), `dashboard.js` (Chart.js, tự cập nhật theo sự kiện realtime), `import-status.js` (trang trạng thái import Excel — polling JSON). Không viết `onclick`/`onsubmit` hay `<script>` inline — CSP chặn.

### Quản lý sản phẩm — `ProductAdminController` (`/admin/products`)

| Method | Path | Mô tả |
|---|---|---|
| GET | `/admin/products` | Danh sách phân trang, filter theo tên / danh mục / loại / trạng thái bán |
| GET | `/admin/products/add` | Form thêm sản phẩm |
| POST | `/admin/products/add` | Tạo sản phẩm, upload nhiều ảnh (`newImages`, tối đa 5MB/file, 25MB/lần gửi) |
| GET | `/admin/products/edit/{id}` | Form sửa sản phẩm |
| POST | `/admin/products/edit/{id}` | Cập nhật (thêm/xóa ảnh, chọn ảnh đại diện) |
| POST | `/admin/products/{id}/delete` | Xóa sản phẩm |
| GET | `/admin/products/export` | Tải file `foodsndrinks-products-yyyyMMdd.xlsx` gồm đúng các sản phẩm mà danh sách đang lọc (cùng tham số `name`, `categoryId`, `type`, `isAvailable`; mọi trang) — `ProductExcelController`. `ROLE_USER` → 403 |
| GET | `/admin/products/import` | Trang import sản phẩm từ Excel (`ProductExcelController`): nút tải file mẫu + form upload |
| GET | `/admin/products/import/template` | Tải file mẫu `foodsndrinks-products-template.xlsx` (cột Tên, Danh mục, Loại, Giá, Mô tả, Còn bán; danh sách chọn cho Loại / Còn bán; sheet "Hướng dẫn" kèm danh mục hiện có) |
| POST | `/admin/products/import` | Upload file `.xlsx` (`file`, multipart + CSRF). Tạo một "lần import" rồi chuyển **ngay** tới trang trạng thái của nó — không chờ đọc/ghi file. File bị từ chối ngay lúc tải lên (không phải `.xlsx`, quá lớn, đang có 3 file chờ xử lý) → thông báo lỗi trên trang import. `ROLE_USER` → 403, thiếu CSRF → 403 |
| GET | `/admin/products/import/{id}` | Trang trạng thái lần import: `Đang chờ xử lý` → `Đang xử lý` → `Hoàn thành` (số sản phẩm thêm / cập nhật / không đổi) hoặc `Thất bại` (bảng lỗi theo dòng, cột, nội dung — hoặc lý do cả file bị từ chối). Tự cập nhật tới khi kết thúc. Mọi admin xem được mọi lần import; id không tồn tại → 404 |
| GET | `/admin/products/import/{id}/status` | JSON trạng thái (`ImportJobResDto`: `status`, `statusLabel`, `terminal`, số liệu, `errors`…) cho `static/js/admin/import-status.js` |

Ảnh upload lưu tại thư mục `UPLOAD_DIR` (mặc định `./uploads`), serve qua `/uploads/**` (cấu hình trong `WebMvcConfig`). Chỉ nhận PNG, JPEG — nội dung file (magic bytes) phải khớp đuôi file, `Content-Type` do trình duyệt gửi không được dùng. Ảnh được decode rồi encode lại (bỏ EXIF/GPS và dữ liệu thừa, áp hướng xoay EXIF, từ chối ảnh trên 40 triệu pixel, thu nhỏ cạnh dài về 2048px); tên file lưu là UUID. GIF/WEBP không được nhận vì JDK không có codec WebP và encode lại GIF làm mất animation.

**Export Excel sản phẩm** (nút "Export Excel" ở `/admin/products` — `service/excel/ProductExportService`): file có **đúng các cột của file mẫu import** (Tên, Danh mục, Loại, Giá, Mô tả, Còn bán) và cùng cách ghi giá trị (Loại là `Đồ ăn`/`Đồ uống`, Còn bán là `Có`/`Không`, Giá là ô số giữ đủ phần thập phân), nên **sửa file rồi import lại sẽ cập nhật đúng các sản phẩm đó** (import là upsert theo tên; dòng không sửa được tính "không đổi"). Sản phẩm không còn danh mục (danh mục đã bị xoá) xuất ra ô Danh mục trống — import lại sẽ báo lỗi dòng đó cho tới khi điền danh mục. Tối đa `app.excel.export.max-rows` dòng (50.000), vượt thì không tạo file và quay lại danh sách kèm thông báo; chống formula injection và audit `DATA_EXPORTED` như export đơn hàng.

**Import sản phẩm từ Excel** (Apache POI — `service/excel/ProductImportService`):

- **File được nhận:** chỉ `.xlsx` thật (đuôi file + magic bytes; `Content-Type` của trình duyệt không được tin), tối đa `app.excel.import.max-file-size` (5 MB), `max-rows` (1.000 dòng dữ liệu) và `max-uncompressed-size` (20 MB sau khi giải nén — chống zip bomb, kiểm tra ngay lúc tải lên bằng đúng cách POI đọc file). Mỗi admin có tối đa `max-active-jobs-per-user` (3) file đang chờ/đang xử lý, kể cả khi tải nhiều file cùng lúc. Chỉ sheet đầu tiên được đọc; dòng đầu phải đúng 6 cột của file mẫu. File sai → thông báo lỗi, không đọc tiếp. File được đọc kiểu streaming, công thức trong ô không bao giờ được tính (chỉ dùng giá trị đã lưu).
- **Validate:** mỗi dòng qua đúng ràng buộc của form thêm sản phẩm (`ProductReqDto`): tên bắt buộc ≤ 255 ký tự, danh mục phải tồn tại (theo tên), loại là `Đồ ăn`/`Đồ uống` (hoặc `FOOD`/`DRINK`), giá > 0 và ≤ 99.999.999,99 với tối đa 2 chữ số thập phân, mô tả ≤ 16.000 ký tự, "Còn bán" là `Có`/`Không` (trống = Có). Thông báo lỗi không lặp lại nội dung ô.
- **Thêm mới hay cập nhật (upsert theo tên):** tên trùng **chính xác** một sản phẩm đã có → cập nhật sản phẩm đó (danh mục, loại, giá, mô tả, còn bán — mô tả để trống sẽ xoá mô tả cũ; tên, slug và ảnh giữ nguyên); dòng giống hệt sản phẩm đang có → bỏ qua ("không đổi"); tên chưa có → thêm mới (slug sinh tự động). MySQL so sánh tên không phân biệt hoa/thường và dấu, nên tên chỉ "gần trùng" (vd. `Bơ khô` khi đã có `Bò kho`) là **lỗi dòng** — không bao giờ tự cập nhật một sản phẩm trông khác tên. Trùng tên giữa hai dòng trong file cũng là lỗi.
- **Tất cả hoặc không:** có một dòng lỗi thì không dòng nào được lưu; không có lỗi thì mọi dòng được ghi trong một transaction. Dữ liệu đổi giữa lúc kiểm tra và lúc ghi (người khác vừa tạo sản phẩm cùng tên, xoá danh mục) → rollback cả file và file được kiểm tra lại trên dữ liệu mới.
- **Chạy nền qua queue JMS `excel.import`** (`ImportJobService` → outbox → `ExcelImportConsumer` → `ImportJobProcessor`): mỗi lần import là một dòng `import_jobs`; message chỉ mang id của nó. Message bị giao lại hay gửi trùng không import lần hai — lần import đã kết thúc thì bị bỏ qua, và sản phẩm chỉ được ghi trong cùng transaction chuyển trạng thái sang `Hoàn thành`. Lỗi hệ thống khi xử lý được thử lại 5 lần rồi lần import chuyển `Thất bại` ("Lỗi hệ thống… import lại"); lần import không kết thúc sau 30 phút cũng bị đánh dấu thất bại. Chi tiết broker/DLQ: [README — Messaging](../../README.md#messaging-jms--activemq-artemis).
- **File tạm:** file tải lên nằm trong thư mục riêng `EXCEL_IMPORT_DIR` (mặc định `./import-tmp`, **không** nằm trong thư mục public `/uploads`), tên do server sinh, và bị xoá ngay khi lần import kết thúc. Chạy nhiều instance thì thư mục này phải là volume dùng chung.
- **Trang trạng thái tự cập nhật:** `import-status.js` gọi lại endpoint JSON mỗi 2 giây; khi lần import kết thúc thì tải lại trang để hiển thị kết quả. Ngừng sau 10 phút hoặc 5 lần lỗi liên tiếp (hết phiên, mất kết nối) và hiện thông báo "tải lại trang". Trang import liệt kê 10 lần import gần nhất.
- Audit: `PRODUCT_IMPORT_SUBMITTED` khi tải file lên (người tải, IP, tên file) và `PRODUCTS_IMPORTED` khi ghi xong (người tải, số thêm / cập nhật / không đổi) — cùng `import.id`.

### Quản lý danh mục — `CategoryAdminController` (`/admin/categories`)

| Method | Path | Mô tả |
|---|---|---|
| GET | `/admin/categories` | Danh sách phân trang + filter |
| GET / POST | `/admin/categories/add` | Thêm danh mục (validate, check trùng) |
| GET / POST | `/admin/categories/edit/{id}` | Sửa danh mục |
| POST | `/admin/categories/{id}/delete` | Xóa danh mục |

### Quản lý đơn hàng — `OrderAdminController` (`/admin/orders`)

| Method | Path | Mô tả |
|---|---|---|
| GET | `/admin/orders` | Danh sách phân trang (đơn mới đặt nhất trước), filter theo trạng thái / keyword / mã đơn / khoảng ngày đặt (`from`, `to` dạng `yyyy-MM-dd`, tính cả hai đầu). Ngày sai hoặc `from` sau `to` → hiện thông báo lỗi, danh sách không lọc theo ngày |
| GET | `/admin/orders/export` | Tải file `foodsndrinks-orders-yyyyMMdd.xlsx` gồm đúng các đơn mà danh sách đang lọc (cùng tham số `status`, `keyword`, `orderId`, `from`, `to`; mọi trang). `ROLE_USER` → 403 |
| GET | `/admin/orders/{id}` | Chi tiết đơn hàng |
| POST | `/admin/orders/{id}/status` | Cập nhật trạng thái đơn (`OrderStatus`, trừ `CART` — không chuyển đơn về giỏ hàng: báo lỗi). Giỏ hàng của khách (`CART`) không phải đơn: không hiện ở danh sách/bộ lọc, mở chi tiết hay đổi trạng thái → 404; chỉ khách checkout mới đưa giỏ sang chờ xác nhận. **Hai admin đổi cùng một đơn:** trạng thái chỉ được ghi nếu đơn vẫn ở trạng thái mà request vừa đọc (một câu `UPDATE … WHERE status = <cũ>`); request đến sau không ghi đè mà quay lại trang kèm thông báo "Đơn hàng vừa được người khác cập nhật, vui lòng tải lại trang". Audit `ORDER_STATUS_CHANGED` và thông báo realtime chỉ phát cho lần đổi thật sự xảy ra, `order.status.from` luôn đúng với DB |
| GET | `/admin/orders/pending-count` | JSON `{"pendingCount": n}` — số đơn chờ xác nhận; `static/js/admin/realtime.js` gọi sau mỗi lần kết nối WebSocket, kể cả lần đầu (bù sự kiện lỡ) và để biết session còn sống |

**Export Excel đơn hàng** (nút "Export Excel" ở `/admin/orders`, Apache POI — `service/excel/OrderExportService`): cột Mã đơn, Khách hàng, Ngày đặt, Trạng thái, Số món (tổng số lượng), Tổng tiền (ô số). Tối đa `app.excel.export.max-rows` dòng (mặc định 50.000): bộ lọc khớp nhiều hơn, ngày không hợp lệ hoặc ngày bắt đầu sau ngày kết thúc → không tạo file, quay lại danh sách kèm thông báo. Ô chữ có giá trị bắt đầu bằng `=`, `+`, `-`, `@` (vd. tên khách hàng `=HYPERLINK(...)`) được ghi với style "quote prefix" — Excel hiển thị nguyên văn dạng chữ, không bao giờ tính như công thức (chống formula injection); giá trị ô không bị sửa. Mỗi lần xuất ghi audit `DATA_EXPORTED` (người xuất, số dòng).

### Quản lý người dùng — `UserAdminController` (`/admin/users`)

| Method | Path | Mô tả |
|---|---|---|
| GET | `/admin/users` | Danh sách phân trang, filter theo keyword / role / trạng thái active |
| GET / POST | `/admin/users/{id}/edit` | Sửa thông tin người dùng; ô mật khẩu mới để trống = giữ nguyên, nếu nhập thì theo chính sách mật khẩu 8–64 ký tự (xem [docs/web](../web/README.md#form-login--đăng-ký--authcontroller)). **Đặt lại mật khẩu xoá mọi session đang đăng nhập của tài khoản đó** ngay lúc lưu (audit `SESSION_REVOKED`, `event.reason=PASSWORD_CHANGED`, mỗi session một dòng; socket realtime bị đóng trong ≤ 60s) — nếu bạn đặt lại mật khẩu của chính mình ở đây thì phiên đang dùng được giữ lại (như đổi mật khẩu ở trang hồ sơ), các phiên khác của bạn bị đăng xuất |
| POST | `/admin/users/{id}/toggle-active` | Khóa / mở khóa tài khoản |

### Quản lý góp ý — `SuggestionAdminController` (`/admin/suggestions`)

| Method | Path | Mô tả |
|---|---|---|
| GET | `/admin/suggestions` | Danh sách phân trang, filter theo trạng thái / keyword |
| GET | `/admin/suggestions/{id}` | Chi tiết + form sửa |
| POST | `/admin/suggestions/{id}/update` | Lưu chỉnh sửa góp ý |
| POST | `/admin/suggestions/{id}/status` | Cập nhật trạng thái (`SuggestionStatus`) |

## Thông Báo Cho Admin

Admin nhận thông báo tự động (không cần thao tác trên UI):

- **Đơn hàng mới:** sau khi user checkout thành công → gửi **Slack** (incoming webhook) + **email** tới `ADMIN_NOTIFY_EMAIL`. Chạy async (`@Async`), fire sau khi transaction commit (`@TransactionalEventListener`).
- **Báo cáo doanh thu tháng:** `OrderStatisticsScheduler` chạy cron `ORDER_STATS_CRON` (mặc định 00:05 ngày 1, giờ VN) — email báo cáo tháng vừa kết thúc: tổng doanh thu, số đơn hoàn thành, số đơn theo từng trạng thái (cùng phạm vi: đơn đặt trong tháng đó).

Bật/tắt qua `SLACK_NOTIFY_ENABLED`, `MAIL_NOTIFY_ENABLED`. Xem package `service/notification/`.

### Thông báo realtime (WebSocket + STOMP)

Admin đang mở **bất kỳ trang `/admin/**`** thấy đơn mới ngay, không cần tải lại trang:

- Toast "Đơn mới #id" (số món, tổng tiền, link tới chi tiết đơn) ở góc phải dưới.
- Badge số đơn **chờ xác nhận** (`PENDING`) cạnh mục "Manage Orders" của sidebar — số luôn tính lại từ DB lúc gửi, nên đúng cả khi nhiều admin cùng xử lý đơn.
- Một admin đổi trạng thái đơn (`POST /admin/orders/{id}/status`) → sau commit, mọi admin đang online nhận sự kiện `ORDER_STATUS_CHANGED` (badge cập nhật, dashboard tải lại biểu đồ — doanh thu/top sản phẩm đổi khi đơn sang hoàn thành; không toast) và **chủ đơn** đang mở trang đơn hàng thấy trạng thái mới ([docs/web](../web/README.md#trạng-thái-đơn-realtime)). Luồng: `OrderService.updateStatus` ghi outbox → topic JMS `order.status-changed` → `OrderStatusChangedWebSocketConsumer` → `OrderStatusNotifier` (chủ đơn) + `AdminOrderNotifier`.

Luồng: checkout → outbox → topic JMS `order.placed` → `OrderPlacedWebSocketConsumer` (mỗi instance một subscription non-durable) → `AdminOrderNotifier` → STOMP `/topic/admin/orders` (payload `AdminOrderEventResDto`: `type`, `orderId`, `itemCount`, `totalPrice`, `pendingCount` — không có tên/email/SĐT/địa chỉ khách). Client: `static/js/realtime.js` (kết nối dùng chung) + `static/js/admin/realtime.js`, nạp ở `admin/layout/base.html`; script của từng trang nghe `CustomEvent` `admin:orders-changed` (mỗi sự kiện) và `admin:realtime-resync` (sau mỗi lần kết nối lại).

Bảo mật (chi tiết: [README — Realtime](../../README.md#realtime-websocket--stomp)):

| Tình huống | Kết quả |
|---|---|
| Chưa đăng nhập mở `/ws-stomp` | Chuyển hướng `/login`, không upgrade được |
| `ROLE_USER` SUBSCRIBE `/topic/admin/orders` | Frame ERROR `Access denied`, kết nối bị đóng, audit `WEBSOCKET_ACCESS_DENIED` |
| Frame CONNECT thiếu/sai token CSRF | Frame ERROR `Access denied` (không lặp lại token) |
| Handshake từ origin khác | 403 |
| Client SEND vào `/topic/**`, `/queue/**`, `/app/**` | Bị từ chối (không giả được sự kiện cho admin khác) |
| Admin bị khoá/hạ quyền khi đang mở trang | Socket bị đóng trong ≤ `WEBSOCKET_REVALIDATE_INTERVAL` (60s), audit `SESSION_REVOKED` (`session.type=websocket`) |
| Logout / session hết hạn | Socket bị đóng trong ≤ `WEBSOCKET_REVALIDATE_INTERVAL` (60s) — session nằm trong kho dùng chung giữa các instance, job hỏi lại kho đó mỗi chu kỳ (logout ở instance nào cũng vậy); logout thì trang không kết nối lại được (handshake bị chuyển hướng `/login`) |

Frame WebSocket không gia hạn session HTTP: trang để yên quá 30 phút (timeout session) thì socket bị đóng; trang tự kết nối lại được nếu còn cookie remember-me (đăng nhập lại tự động), không thì realtime dừng và trang hiện thông báo "Tải lại trang" ở cuối màn hình. Mỗi lần nối lại, `realtime.js` lấy token CSRF của session hiện tại qua `GET /csrf-token` (token trong meta của trang gắn với session cũ); bị chuyển hướng `/login` → dừng hẳn (có thông báo). Mở quá `app.websocket.max-connections-per-user` (10) tab có realtime trên một instance → tab vượt dừng ngay với thông báo "quá nhiều tab" (không thử lại liên tục); quay lại tab đó sau khi đóng bớt tab thì nó thử kết nối lại. Mất mạng, deploy, tab bị trình duyệt bóp timer khi để nền → tự nối lại mãi (chờ tối đa 60s), tab hiện lại thì nối ngay. Đăng nhập lại ở tab khác của cùng trình duyệt (id session đổi) → socket đang mở bị đóng ngay rồi nối lại với danh tính mới.

## Xử Lý Lỗi

- Exception nghiệp vụ (`ResourceNotFoundException` → 404, `DuplicateResourceException` → 409, `Exception` khác → 500) được `AdminExceptionHandler` bắt và render view `error/admin/*`.
- Lỗi dispatch cấp servlet (404 URL không tồn tại, 403, 405...) do `GlobalErrorController` xử lý — với URI prefix `/admin/*` sẽ trả về view lỗi admin.
- Thông báo thao tác thành công/thất bại trên UI dùng `RedirectAttributes` (flash message).

## Monitoring

Admin đã đăng nhập có thể truy cập Actuator: `/actuator/health` (chi tiết), `/actuator/metrics`, `/actuator/info`, `/actuator/caches` (chỉ dev).
