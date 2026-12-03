# Bài làm Applied AI

Họ tên:
Mã sinh viên:
Lớp:
Repository:
Công cụ AI đã dùng (ví dụ ChatGPT, Gemini, Claude, Copilot):

## 1. Nhật ký dùng AI (Mục 4.4 – tối thiểu 5 dòng, mỗi dòng đủ 4 cột)

| # | Bạn hỏi / giao việc gì cho AI | AI trả lời / sinh ra gì (tóm tắt) | Bạn giữ, sửa hay bỏ – vì sao | Bạn kiểm chứng bằng cách nào (lệnh, test, kết quả) |
|---|---|---|---|---|
| 1 |  |  |  |  |
| 2 |  |  |  |  |
| 3 |  |  |  |  |
| 4 |  |  |  |  |
| 5 |  |  |  |  |

## 2. Lỗi đã sửa (Mục 4.1)

| Lỗi | Nguyên nhân (tệp, dòng) | Cách sửa | Test chứng minh |
|---|---|---|---|
| B1 | `TicketService.java` (dòng 38): sắp xếp `Sort.by("createdAt").ascending().and(Sort.by("id").ascending())` đưa ticket cũ nhất lên đầu; đồng thời chưa chuẩn hóa `status`/`priority` rỗng (`""`). | Đổi sang `Sort.by("createdAt").descending().and(Sort.by("id").descending())` và chuẩn hóa `status`/`priority` rỗng thành `null` tại `TicketService.java` (dòng 38–40); bổ sung chuẩn hóa `category` rỗng ở `ArticleController.java` (dòng 24). | `TicketBugFixTest.b1_listTicketsSortedNewestFirstWithIdDescTieBreaker` (trước sửa: FAIL với `[]`/thứ tự cũ trước; sau sửa: PASS với `[4, 2, 1, 3]` và tie-breaker `id DESC`). |
| B2 | `TicketService.java` (dòng 22): `CHUYEN` cho phép chuyển trực tiếp `"OPEN"` -> `List.of("IN_PROGRESS", "CLOSED")`. | Sửa `"OPEN"` thành `List.of("IN_PROGRESS")` tại `TicketService.java` (dòng 22). | `TicketBugFixTest.b2_disallowOpenToClosedAndAllowValidTransitions` (trước sửa: `OPEN -> CLOSED` trả `200`; sau sửa: trả `409 INVALID_TRANSITION`, các bước hợp lệ `200`). |
| B3 | `TicketService.java` (dòng 65–67): kiểm tra `if (moi.equals("CLOSED"))` để ghi `resolvedAt` thay vì `RESOLVED`. | Đổi điều kiện thành `if (moi.equals("RESOLVED"))` tại `TicketService.java` (dòng 67); giữ nguyên xóa `resolvedAt = null` khi chuyển `IN_PROGRESS`. | `TicketBugFixTest.b3_setResolvedAtOnResolvedAndClearOnReopen` (trước sửa: `resolvedAt` là `null` khi sang `RESOLVED`; sau sửa: có giá trị khi `RESOLVED`, về `null` khi mở lại `IN_PROGRESS`, giữ nguyên khi `CLOSED`). |

## 3. Tính năng AI POST /api/ai/triage (Mục 4.3)

### Prompt hệ thống bạn dùng (dán nguyên văn)

### Bạn xử lý thế nào khi mô hình trả sai định dạng, bịa dữ liệu, hoặc dịch vụ lỗi

### Một lần AI (trợ lý lập trình) gợi ý sai và bạn phát hiện ra
