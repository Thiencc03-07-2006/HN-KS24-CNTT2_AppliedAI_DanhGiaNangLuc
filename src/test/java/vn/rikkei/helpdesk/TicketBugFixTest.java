package vn.rikkei.helpdesk;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import vn.rikkei.helpdesk.ticket.Ticket;
import vn.rikkei.helpdesk.ticket.TicketRepository;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class TicketBugFixTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private TicketRepository ticketRepository;

    @Test
    void b1_listTicketsSortedNewestFirstWithIdDescTieBreaker() throws Exception {
        // data.sql: id=4 (-2h), id=2 (-6h), id=1 (-30h), id=3 (-80h)
        // Tham số tìm kiếm null (bỏ qua param)
        mvc.perform(get("/api/tickets?page=0&size=10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[*].id", contains(4, 2, 1, 3)));

        // Tham số tìm kiếm chuỗi rỗng
        mvc.perform(get("/api/tickets?status=&priority=&page=0&size=10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[*].id", contains(4, 2, 1, 3)));

        // Tham số tìm kiếm chỉ chứa khoảng trắng
        mvc.perform(get("/api/tickets?status=   &priority=  &page=0&size=10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[*].id", contains(4, 2, 1, 3)));

        // Tạo 2 ticket có createdAt cố định bằng nhau hoàn toàn (tương lai +1h để đứng đầu danh sách) -> id DESC
        LocalDateTime fixedTime = LocalDateTime.now().plusHours(1).withNano(0);
        Ticket olderId = saveTicketAt("S1", fixedTime);
        Ticket newerId = saveTicketAt("S2", fixedTime);

        mvc.perform(get("/api/tickets?page=0&size=10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[*].id", contains(
                        newerId.getId().intValue(),
                        olderId.getId().intValue(),
                        4, 2, 1, 3)))
                .andExpect(jsonPath("$.content[0].subject").value("S2"))
                .andExpect(jsonPath("$.content[1].subject").value("S1"));
    }

    private Ticket saveTicketAt(String subject, LocalDateTime createdAt) {
        Ticket t = new Ticket();
        t.setCustomerEmail("tie@example.com");
        t.setSubject(subject);
        t.setBody("Noi dung");
        t.setPriority("MEDIUM");
        t.setStatus("OPEN");
        t.setCreatedAt(createdAt);
        return ticketRepository.save(t);
    }

    @Test
    void b2_disallowOpenToClosedAndAllowValidTransitions() throws Exception {
        // Ticket 1 đang OPEN -> không được chuyển thẳng sang CLOSED
        mvc.perform(patch("/api/tickets/1/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CLOSED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("INVALID_TRANSITION"));

        // IN_PROGRESS -> CLOSED cũng bị chặn
        mvc.perform(patch("/api/tickets/2/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CLOSED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("INVALID_TRANSITION"));

        // Các bước hợp lệ vẫn chạy: OPEN -> IN_PROGRESS -> RESOLVED -> CLOSED
        mvc.perform(patch("/api/tickets/1/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"IN_PROGRESS\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"));

        mvc.perform(patch("/api/tickets/1/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESOLVED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"));

        mvc.perform(patch("/api/tickets/1/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CLOSED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));

        // CLOSED -> IN_PROGRESS bị chặn
        mvc.perform(patch("/api/tickets/1/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"IN_PROGRESS\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("INVALID_TRANSITION"));
    }

    @Test
    void b3_setResolvedAtOnResolvedAndClearOnReopen() throws Exception {
        // Ticket 2 đang IN_PROGRESS -> RESOLVED phải ghi resolvedAt
        mvc.perform(patch("/api/tickets/2/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESOLVED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.resolvedAt", notNullValue()));

        // Mở lại RESOLVED -> IN_PROGRESS phải đặt resolvedAt = null
        mvc.perform(patch("/api/tickets/2/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"IN_PROGRESS\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.resolvedAt", nullValue()));

        // Chuyển lại RESOLVED rồi CLOSED vẫn giữ resolvedAt
        mvc.perform(patch("/api/tickets/2/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESOLVED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resolvedAt", notNullValue()));

        mvc.perform(patch("/api/tickets/2/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CLOSED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.resolvedAt", notNullValue()));
    }
}
