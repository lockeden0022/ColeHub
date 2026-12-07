# ColeHub — Tổng quan dự án

Fork GPL v3 của NuvioMedia/NuvioMobile, rebrand thành ColeHub với mô hình membership Free/Premium.

## Cấu trúc

```
colehub/
├── app/        # Fork NuvioMobile đã rebrand (Kotlin Multiplatform)
└── backend/    # Cloudflare Workers API + Admin Dashboard
```

## Kiến trúc

- **Admin (chủ) kiểm soát nguồn phim hoàn toàn**: user không thêm/sửa addon được. App fetch `GET /api/config` khi khởi động → danh sách sources theo tier. Đổi nguồn trên dashboard = mọi user nhận ngay, không cần update app.
- **Premium gate ở server**: sources Premium chỉ trả về khi server xác nhận tier. Crack app client không bypass được.
- **Kích hoạt manual**: user donate kèm Install ID (hiển thị trong Settings → About → ColeHub Premium) → admin tạo mã trong dashboard → user nhập mã trong app.
- **Local-only**: thư viện + tiến trình xem lưu local, không cloud sync (đã cắt phụ thuộc Supabase khỏi luồng chính — code Supabase vẫn còn trong codebase nhưng không dùng nếu không đăng nhập).

## Backend (backend/)

### Deploy lần đầu

```bash
cd backend
npm install
# Tạo D1 database + KV namespace (lần đầu):
npx wrangler d1 create colehub-db
npx wrangler kv namespace create CONFIG
# → cập nhật database_id và id vào wrangler.toml
npx wrangler d1 migrations apply colehub-db --remote
# Set admin token (secret):
npx wrangler secret put ADMIN_TOKEN
# Deploy:
npx wrangler deploy
```

### Sử dụng

- Dashboard: `https://colehub-api.<subdomain>.workers.dev/` — đăng nhập bằng ADMIN_TOKEN
- **Tab Nguồn phim**: danh sách manifest URL cho Free/Premium (premium nhận cả free)
- **Tab Mã kích hoạt**: tạo mã (có ghi chú tên người donate, ngày hết hạn tùy chọn), thu hồi
- **Tab Thành viên**: xem thiết bị, nâng/hạ tier thủ công, ban thiết bị

### API

| Endpoint | Mô tả |
|---|---|
| `POST /api/register` | `{install_id}` — app tự đăng ký thiết bị |
| `GET /api/config?install_id=` | → `{tier, sources[]}` theo tier |
| `POST /api/activate` | `{install_id, code}` — đổi mã lấy premium |
| `GET /api/me?install_id=` | trạng thái tier |
| `/api/admin/*` | Bearer ADMIN_TOKEN |

## App (app/)

### Build Android

```bash
# Cần Android SDK — cài đặt:
mkdir -p ~/android-sdk/cmdline-tools && cd ~/android-sdk/cmdline-tools
curl -O https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
unzip commandlinetools-linux-*.zip && mv cmdline-tools latest
yes | ~/android-sdk/cmdline-tools/latest/bin/sdkmanager --licenses
~/android-sdk/cmdline-tools/latest/bin/sdkmanager "platforms;android-36" "build-tools;36.0.0" "platform-tools"
echo "sdk.dir=$HOME/android-sdk" > app/local.properties

# Build:
cd app && ./gradlew :androidApp:assembleFullDebug
# APK: androidApp/build/outputs/apk/full/debug/
```

Lưu ý: maven central hay rate-limit (429) — `settings.gradle.kts` đã config mirror Google Cloud. Nếu vẫn lỗi, chạy lại vài lần (gradle cache lại phần đã tải).

### Build iOS (cần macOS)

```bash
env NUVIO_IOS_DISTRIBUTION=full xcodebuild \
  -project iosApp/iosApp.xcodeproj -scheme iosApp \
  -configuration Debug -sdk iphonesimulator \
  CODE_SIGNING_ALLOWED=NO build
```

Release IPA cho AltStore cần Apple Developer account hoặc ký bằng chứng chỉ free (7 ngày).

### Cấu hình backend URL

`composeApp/src/commonMain/kotlin/com/nuvio/app/core/config/ColeHubRemoteConfig.kt` — `ColeHubConfig.API_BASE`. Cập nhật sau khi deploy worker.

### TMDB API key

Đăng ký free ở themoviedb.org → Settings → API. Thêm vào `app/local.properties`:
```
TMDB_API_KEY=<key>
```

### GPL v3 — nghĩa vụ

Khi phân phối APK/IPA phải cung cấp source cho người nhận. Repo public trên GitHub là cách tuân thủ đơn giản nhất.

## Roadmap còn lại

- [ ] Deploy backend lên Cloudflare production
- [ ] Cập nhật API_BASE trong app sau deploy
- [ ] Tạo repo GitHub public, push code
- [ ] Build release APK (ký keystore riêng)
- [ ] Build IPA + store.json cho AltStore
- [ ] TMDB API key riêng
- [ ] Xóa phần còn lại của Supabase/membership cũ (cleanup, không blocking)
