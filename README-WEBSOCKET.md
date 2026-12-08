# MiniCam WebSocket + H.264 + điều khiển Camera1

Bản này được phát triển từ dự án MiniCam gốc. Android minSdk 21, dùng Camera1 và MediaCodec.

## Mở trang xem
- Bật H.264 trong ứng dụng MiniCam, nhấn BẮT ĐẦU.
- Trên thiết bị cùng Wi-Fi mở `http://IP-điện-thoại:8080`.
- JMuxer 2.1.4 được đóng gói bên trong APK tại `assets/jmuxer.min.js`; trang web tải thư viện từ chính điện thoại qua `/jmuxer.min.js`. Trình duyệt và điện thoại không cần Internet khi xem.
- Khi build APK lần đầu, Gradle tự tải JMuxer từ jsDelivr (dự phòng unpkg) vào `app/src/main/assets`; máy build cần Internet. Nếu file đã có trong assets thì không cần tải lại.
- Nếu H.264/JMuxer không hoạt động, có thể mở trực tiếp `/video` để xem MJPEG.

## Điều khiển WebSocket JSON
- `{"cmd":"zoom","val":15}`: zoom theo index Camera.Parameters.
- `{"cmd":"quality","bitrate":1200000,"fps":20}`: đổi bitrate tức thì bằng MediaCodec.setParameters và điều chỉnh preview FPS.
- `{"cmd":"switch_cam"}`: đổi camera trước/sau nếu máy có camera trước.
- `{"cmd":"motion","enable":true,"sens":25}`: phát hiện chuyển động bằng lấy mẫu luma NV21.
- `{"cmd":"misc","torch":true}`: bật/tắt đèn flash nếu camera hiện tại hỗ trợ.
- `{"cmd":"mode","mode":"moon"}` hoặc `normal`, `night`, `landscape`.
- `{"cmd":"play_sound","type":"alarm"}` hoặc `warning`: phát âm báo trên điện thoại.
- `{"cmd":"capture"}`: chụp ảnh bằng kích thước picture lớn nhất Camera1 báo hỗ trợ; ảnh lưu tạm ở `/shot.jpg`.

## Sự kiện từ điện thoại
- `{"event":"motion_detected"}` khi phát hiện chuyển động.
- Thông tin pin và nhiệt độ được gửi định kỳ qua WebSocket.

## Giới hạn cần biết
- Camera1/MediaCodec và các mức zoom/flash/scene mode phụ thuộc firmware Oppo A37f; không phải mọi chế độ đều được hỗ trợ.
- Chất lượng 400 kbps / 1.2 Mbps / 2.5 Mbps là bitrate yêu cầu; encoder có thể giới hạn hoặc từ chối trên một số firmware.
- MP3 chọn từ trình duyệt được gửi qua WebSocket đến Oppo (giới hạn 8 MB) và phát bằng MediaPlayer; hai nút âm báo phát tone có sẵn trên Oppo.
- Ảnh `/shot.jpg` dùng kích thước picture lớn nhất mà Camera1 báo hỗ trợ; cần kiểm tra thực tế độ phân giải từ thiết bị.
- Chưa có Android SDK/Gradle trong môi trường chỉnh sửa để build APK; cần chạy workflow GitHub Actions hoặc Android Studio.
