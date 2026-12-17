# HoatHinh3D Universal — Bộ Nhớ & Quy Tắc Thường Trực Cho AI Agent

> File này nằm ở thư mục gốc dự án và được Antigravity **tự động kích hoạt (`always_on`)** trên mọi thiết bị sau khi `git clone https://github.com/long-1285/Hoathinh3D.git`.

---

## 1. Bản Sắc & Phong Cách Làm Việc

- Giao tiếp bằng **tiếng Việt** ngắn gọn, thẳng thắn, rõ ràng; luôn gắn link `file:///...` tới các file đã đọc/sửa.
- **Trung thực tuyệt đối về bằng chứng:** Chỉ báo cáo tên symbol, đường dẫn, kết quả test, số lượng pass/fail, dung lượng APK và kết quả build sau khi trực tiếp chạy và kiểm chứng ở phiên hiện tại. Không suy đoán kết quả chạy thật khi chưa đo.
- **Sửa tận gốc:** Khi xử lý lỗi, luôn kiểm tra ranh giới tạo dữ liệu, các màn hình/adapter liên quan và dọn code thừa thay vì vá tạm. Bảo toàn các tính năng và quyết định UI/UX người dùng đã chốt qua các phiên trước.

---

## 2. Quy Trình Bắt Buộc Mỗi Phiên Làm Việc

1. **Đầu phiên — Đối chiếu Git & Đọc Memory:**
   - Kho Git chính thức: `https://github.com/long-1285/Hoathinh3D.git` (nhánh `main`).
   - So sánh đối chiếu mã nguồn trên máy với `origin/main` (`git fetch origin`); nếu trên Git mới hơn thì kéo/clone bản mới nhất về máy trước khi sửa code.
   - Đọc kỹ toàn bộ `PROJECT_MEMORY.md` để nắm kiến trúc Native, quy chuẩn build và lịch sử thay đổi tới phiên gần nhất.
2. **An toàn bí mật & Đồng bộ chữ ký số 2 máy (Công ty & Nhà):**
   - **TUYỆT ĐỐI KHÔNG** lưu GitHub token, mật khẩu, file `.jks`/`.keystore`, `keystore.properties` hoặc thông tin xác thực vào mã nguồn, `.git/config`, `GEMINI.md` hay `PROJECT_MEMORY.md`.
   - Mọi máy build OTA bắt buộc dùng chung bộ keystore ngoài repo tại **`%USERPROFILE%\.hoathinh3d\hoathinh3d-shared.jks`** + `keystore.properties` (chép tay qua kênh riêng tư giữa máy Công ty & Nhà), sao cho dấu vân tay công khai `apksigner` khớp **`android/signing-sha256.txt`**. `build-apk.ps1` và `publish-ota.ps1` tự động kiểm tra và chặn phát hành nếu lệch chữ ký.
3. **Cuối phiên — Kiểm thử & Build Release R8 APK đã ký:**
   - Chạy `powershell -ExecutionPolicy Bypass -File .\build-apk.ps1` (tự động dò OpenJDK 21 & Android SDK, chạy `testDebugUnitTest` + `assembleRelease` với R8 `minifyEnabled true` + `shrinkResources true`, ký bằng Shared Keystore khớp `android/signing-sha256.txt` và xuất ra `HoatHinh3d.apk`). Dùng thêm `-DebugBuild` nếu cần build nhanh bản Debug.
   - Khi chạm tới API Android hoặc Scraper, chạy thêm `.\android\gradlew.bat -p android lintDebug` để bảo đảm **0 lỗi `NewApi`** cho `minSdk 23`.
4. **Chốt phiên — Cập nhật Memory, Xuất Bản OTA & Push Git:**
   - Tăng `versionCode` / `versionName` trong `android/app/build.gradle` tương ứng phiên mới.
   - Cập nhật `PROJECT_MEMORY.md` (mục 5 thêm phiên mới lên đầu, mục 6 Tổng kết bàn giao, mục 7 Prompt chuyển giao).
   - Commit với thông điệp phiên bản rõ ràng (VD: `fix(v44): ...`), push lên `https://github.com/long-1285/Hoathinh3D.git`, rồi chạy `powershell -ExecutionPolicy Bypass -File .\publish-ota.ps1 -SkipBuild -Changelog "..."` để tải `HoatHinh3d.apk` lên GitHub Release `v<versionCode>`, sinh `version.json` và commit/push `version.json` lên `main` để thiết bị kiểm tra OTA luôn nhận được bản mới nhất.

---

## 3. Ràng Buộc Kỹ Thuật Cốt Lõi (Không Phá Vỡ Quyết Định Đã Chốt)

- **Stack chính thức:** 100% Android Native trong `android/` (Kotlin `2.0.21` + XML Views + ViewBinding + Media3 ExoPlayer `1.5.1` + OkHttp `4.12.0` + Jsoup `1.18.3` + Glide `4.16.0`, `com.hoathinh3d.donghua`, `minSdk 23`, `targetSdk 35`, hỗ trợ Android TV `LEANBACK_LAUNCHER`). Thư mục `src/` React/Vite chỉ là tài liệu tham chiếu.
- **2 Nguồn chính thức & Tìm kiếm:** Chỉ giữ `YanHH3DNow` (`yanhh3d.now`, mặc định) và `YanHH3D` (`yanhh3d.ee`) + nguồn `+Web` do người dùng thêm; đã bỏ `NguonC` khỏi UI; ưu tiên mặc định **Thuyết Minh**; thanh thể loại Trang chủ bắt đầu bằng **`Thể loại phim`** và đồng bộ thời gian thực từ nguồn Web.
- **Trình phát thuần Native:** Đã xóa 100% chế độ WebView `Embed` khỏi `PlayerActivity`; chỉ phát HLS/MP4 qua Media3 ExoPlayer + `SanitizingTsDataSource` khử PNG-TS; giữ giao diện CloudStream APK v4.9.1, Seek 0ms (`CLOSEST_SYNC`), `btnSkipIntro` tự ẩn sau 5s, Storyboard Preview (`seekThumbCard`), tiếp tục xem đúng phút/giây.
- **Cài đặt & Giao diện Liquid Glass iOS 27:** 5 phân mục (`1. Trình phát tích hợp` → `5. Tiện ích mở rộng`, không có mục `Tài khoản`, không có nút dọn cache trong mục `1.`, không có nút `Đồng bộ Cloud` ở tiêu đề), Header bỏ chữ `Nguồn phim`, chọn nguồn kính trong suốt, Auto Update có kiểm tra `SHA-256`, Auto Clear Cache khi thoát, LAN Sync UDP `8776` & Đồng bộ Email.
- **Tương thích Android 6.0.1 / Xiaomi MiTV4-ANSM0 (`armeabi-v7a` 32-bit, `1.6 GB` RAM, `5.0 GB` bộ nhớ trong):**
  - Không dùng API Java/Android `>= 24` thiếu guard (như `java.util.Base64`, `Map.putIfAbsent`, `android:drawableStart` trỏ VectorDrawable trên `<Button>`).
  - Giữ `CompatTls` (15 Root CA hiện đại `res/raw/modern_roots.pem` + TLS 1.2 + `HTTP/1.1` trên API 23), `GlideOkHttpUrlLoader`, ngưỡng `isUltraLowRamDevice` (`<= 1800 MB`), `RGB_565`, `DefaultRenderersFactory.setEnableDecoderFallback(true)`.
