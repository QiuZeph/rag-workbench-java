package com.ragworkbench.error;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GlobalExceptionHandlerTest {
    private final org.springframework.test.web.servlet.MockMvc mvc =
            MockMvcBuilders.standaloneSetup(new FailingController())
                    .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void knownErrorsKeepTheirStatusAndSafeDetails() throws Exception {
        mvc.perform(get("/known"))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().json("""
                        {"error":{"code":"LIMITED","message":"请稍后重试。","retryable":true,"details":{"seconds":3}}}
                        """));
    }

    @Test
    void unexpectedErrorsUseAGenericMessage() throws Exception {
        mvc.perform(get("/unexpected"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().json("""
                        {"error":{"code":"INTERNAL_ERROR","message":"服务处理失败。","retryable":true,"details":{}}}
                        """));
    }

    @RestController
    static class FailingController {
        @GetMapping("/known")
        void known() {
            throw new RagException("LIMITED", "请稍后重试。", HttpStatus.TOO_MANY_REQUESTS,
                    true, Map.of("seconds", 3));
        }

        @GetMapping("/unexpected")
        void unexpected() {
            throw new IllegalStateException("This text is internal");
        }
    }
}
