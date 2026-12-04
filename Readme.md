# Cấu trúc build tools

```text
   root:
      -> build-tools: Chứa công cụ build 
      -> windows -> build.gradle.kts: Công cụ build cho ứng dụng windows -> task: windows
                 -> C++, C# Desktop project
                 -> installer: Inno setup iss script

      -> uwp     -> build.gradle.kts: Build cho uwp 
      -> uwp-res -> Tài nguyên cho uwp
      -> uwp-store: Chứ bản build dành cho phân phối Windows Store
      
      -> linux   -> hiện tại chúng tôi chưa có kế hoạch gì với linux, các dự án trước đây đã bị ngưng tại thời vô thời hạn.
     
      -> android 
                 -> app: Module chính chứa source code và hỗ trợ dài hạn, lts
                 -> global: Bản phát hành chính thức cho Google Play
                 -> wear: Module cho wearOS

      -> deploy  -> exe.txt: key deploy file cài đặt exe (windows).
                 -> uwp.txt: key cho deploy uwp (appxbundle)
                 -> uwpzip.txt: key cho deploy gói ZIP UWP

Key deploy Google Play Store nằm ở trên thư mục dự án: 
  ../vnapps-publish.json
```
# Task:

+ project-init: khởi tạo cấu trúc thư mục chuẩn
+ window: deploy window app
+ uwp: deploy uwp app

Chạy từ thư mục gốc của repository bằng Gradle đã cài trên máy:

```powershell
gradle -p build-tools buildUwp  # Chỉ build gói UWP
gradle -p build-tools uwp      # Build và deploy gói UWP
```

Task `buildUwp` dọn `uwp/{project}/AppPackages`, tăng version trong `uwp/manifest.json`, đồng bộ ba phần version vào `Package.appxmanifest` và giữ nguyên revision thứ tư. Sau build, task xác nhận bundle trong thư mục `_Test`, chép `readme.txt` và `huongdan.txt` vào đó trước khi nén nội dung thành ZIP, đưa ra hai tệp `uwp/{project}/AppPackages/{applicationId}-{version}.appxbundle` và `uwp/{project}/AppPackages/{applicationId}-{version}.zip`, rồi xóa thư mục `_Test`. Task `uwp` deploy bundle bằng `deploy/uwp.txt` và ZIP bằng `deploy/uwpzip.txt`.


# Quy định phiên bản cho dự án VC14

Mọi dự án C++ dùng Visual Studio 2015 / VC14 phải có hai file `BuildInfo.rc.h` và `BuildInfo.h` trong thư mục dự án, cùng vị trí với `manifest.json` và `.vcxproj`.

`manifest.json` là nguồn thông tin phiên bản duy nhất. Hai header được sinh từ manifest; không duy trì phiên bản riêng trong mã C++, resource hoặc cấu hình Inno Setup.

## BuildInfo.rc.h

Chứa macro dùng cho Windows resource compiler:

```cpp
// Generated from manifest.json by Gradle vc-innit.
#define APP_FILE_VERSION 1,1,15,0
#define APP_VERSION_TEXT "1.1.15\0"
```

- `APP_FILE_VERSION`: bốn thành phần số ngăn bằng dấu phẩy. Nếu `version` chỉ có ba thành phần thì thêm `0` ở cuối.
- `APP_VERSION_TEXT`: giữ nguyên chuỗi `version` trong manifest và thêm ký tự kết thúc `\0`.
- Mỗi thành phần version phải nằm trong `0..65535`, phù hợp với version resource của EXE.
- File `.rc` phải include `BuildInfo.rc.h`, dùng `APP_FILE_VERSION` cho `FILEVERSION`/`PRODUCTVERSION`, dùng `APP_VERSION_TEXT` cho chuỗi `FileVersion`/`ProductVersion`.

Ví dụ:

```rc
#include "BuildInfo.rc.h"
1 VERSIONINFO
FILEVERSION APP_FILE_VERSION
PRODUCTVERSION APP_FILE_VERSION
BEGIN
    BLOCK "StringFileInfo"
    BEGIN
        BLOCK "040904b0"
        BEGIN
            VALUE "FileVersion", APP_VERSION_TEXT
            VALUE "ProductVersion", APP_VERSION_TEXT
        END
    END
    BLOCK "VarFileInfo"
    BEGIN
        VALUE "Translation", 0x409, 1200
    END
END
```

## BuildInfo.h

Chứa danh tính và phiên bản để mã C++ sử dụng:

```cpp
#pragma once
// Generated from manifest.json by Gradle vc-innit.
namespace BuildInfo {
static const wchar_t* const ApplicationId = L"windows.remotekeys";
static const wchar_t* const Version = L"1.1.15";
static const unsigned long Build = 15;
}
```

Ánh xạ bắt buộc:

| Trường manifest | Giá trị sinh ra |
| --- | --- |
| `applicationId` | `BuildInfo::ApplicationId` |
| `version` | `BuildInfo::Version`, `APP_FILE_VERSION`, `APP_VERSION_TEXT` |
| `build` | `BuildInfo::Build` |

`build` là số nguyên không âm trong phạm vi `unsigned long` của VC14. Đọc trực tiếp từ manifest; không suy ra build từ thành phần thứ ba của version.

## Task Gradle vc-innit

Task nằm trong `build.gradle.kts` ở gốc. Chạy từ thư mục gốc:

```text
gradle vc-innit
```

Với RemoteKeys, task đọc `windows/RemoteKeys/manifest.json` và tạo hoặc cập nhật hai header trong `windows/RemoteKeys`. Task kiểm tra ID, version và build trước khi ghi, chỉ ghi lại file nếu nội dung thay đổi.

Task chỉ đồng bộ thông tin phiên bản: không tăng version/build, không dọn `dist`, không biên dịch, không tạo Setup và không deploy. Tên task chuẩn là `vc-innit`; `windows-version` là alias tương thích.

Visual Studio và đường build VC14 trực tiếp gọi `vc-innit` trước biên dịch. Pipeline `windows`/`windows-setup` sinh header trước khi gọi MSBuild và đặt `RemoteKeysVersionGenerated=true` để tránh gọi Gradle lồng nhau.

Khi đóng gói, phiên bản trong EXE x86, EXE x64, Setup và manifest phải khớp. Gradle phải từ chối đóng gói hoặc deploy nếu phát hiện lệch phiên bản.
