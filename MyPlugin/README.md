# MyPlugin

Plugin quản trị cho Paper 26.4, Java 25.

## Tính năng
- `/mp menu`, `/admin`: menu quản trị.
- Vật phẩm Compass có PDC riêng để mở menu.
- `/money [player]`, `/pay <player> <amount>`.
- `/shop`: cửa hàng GUI cấu hình trong `config.yml`.
- `/mp give <player>`, `/mp reload`.
- `/mp set|add|take <player> <amount>`.
- SQLite lưu số dư trong `plugins/MyPlugin/economy.db`.
- Bảo vệ phá/đặt block trong bán kính quanh spawn; chặn block bị phá bởi vụ nổ trong vùng.
- Cảnh báo staff khi một người chơi phá block quá nhanh. Chỉ cảnh báo, không tự động kick/ban.

## Build
Yêu cầu JDK 25 và Gradle 9.2.1+:
```bash
gradle build
```
File đầu ra: `build/libs/MyPlugin-1.0.0.jar`

## Cài đặt
1. Sao lưu server và thư mục `plugins`.
2. Tải `MyPlugin-1.0.0.jar` vào `plugins/`.
3. Khởi động lại Paper.
4. Chỉnh `plugins/MyPlugin/config.yml`.
5. Cấp quyền `myplugin.admin` cho quản trị viên.

## Lệnh và quyền
- `myplugin.admin`: quyền quản trị.
- `myplugin.menu`: mở menu.
- `myplugin.economy`: dùng tiền và chuyển tiền.
- `myplugin.economy.admin`: dự phòng quyền quản lý kinh tế; các lệnh `/mp set|add|take` hiện yêu cầu `myplugin.admin`.
- `myplugin.bypass`: bỏ qua bảo vệ spawn và cảnh báo tốc độ phá block.
- `myplugin.alerts`: nhận cảnh báo.

## Giới hạn bảo mật
Đây là lớp bảo vệ cơ bản, không thay thế plugin anti-cheat chuyên dụng hoặc plugin claim/rollback như CoreProtect. Spawn protection không phải hệ thống claim theo chủ sở hữu. Kiểm tra phá block theo tốc độ chỉ phát cảnh báo, có thể báo nhầm khi dùng beacon/hiệu ứng hoặc công cụ nhanh.
