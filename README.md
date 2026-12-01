# Marvel Comic Reader VN (Android)

Ứng dụng đọc truyện tranh Marvel cá nhân trên điện thoại Android tích hợp:
- **Tìm kiếm & cào truyện tự động Online** (ReadAllComics & hỗ trợ dán link chương truyện trực tiếp).
- **Tải về máy đọc Offline** + hỗ trợ **Nhập file .CBZ** từ bộ nhớ điện thoại.
- **Tự động Việt hóa bóng thoại bằng AI Offline** (Google ML Kit OCR + ML Kit On-Device Translation Anh -> Việt), tự động lấy mẫu màu nền bóng thoại và tự căn cỡ chữ tiếng Việt.
- **2 chế độ đọc**: Cuộn dọc (Webtoon) & Lật ngang, hỗ trợ nhấn đúp/chụm 2 ngón phóng to.

## Cách tạo file APK nhanh qua GitHub Actions
1. Tạo 1 repository mới trên GitHub và đẩy toàn bộ thư mục dự án này lên nhánh `main`.
2. Vào tab **Actions** -> chọn workflow **Build Marvel Reader APK** -> đợi khoảng 2–3 phút.
3. Tải file **MarvelReaderApp-debug-apk** trong mục **Artifacts**, giải nén lấy `app-debug.apk` cài trực tiếp lên điện thoại.
