package com.ragworkbench.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragworkbench.contract.ChatMode;
import com.ragworkbench.contract.ChatRequest;
import com.ragworkbench.generate.AskRequest;
import com.ragworkbench.generate.ChatService;
import com.ragworkbench.provider.CancellationToken;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.concurrent.CancellationException;

@RestController
public class ChatController {
    private final ChatService chat;
    private final ObjectMapper json;

    public ChatController(ChatService chat, ObjectMapper json) {
        this.chat = chat;
        this.json = json;
    }

    @PostMapping("/api/chat/ask")
    ChatService.AskResult ask(@RequestBody(required = false) JsonNode body) {
        var input = new ApiInput(body);
        var request = new AskRequest(input.requiredText("question"), input.bool("fastMode"),
                input.role(), input.department(), input.ids("docIds", 0), input.headings(),
                input.integer("topK", 1, 50), input.bool("bypassCache"),
                input.enumeration("mode", ChatMode::fromValue));
        return chat.ask(request, new CancellationToken());
    }

    @PostMapping("/api/chat")
    ResponseEntity<SseEmitter> chat(@RequestBody(required = false) JsonNode body,
                                    @RequestHeader(value = ApiInput.CLIENT_ID_HEADER, required = false) String rawClientId) {
        String clientId = ApiInput.clientId(rawClientId);
        var input = new ApiInput(body);
        var request = new ChatRequest(input.requiredId("sessionId"), input.requiredText("question"), input.ids("docIds", 0),
                input.bool("fastMode"), input.bool("enableSemanticVerify"), input.role(), input.department(),
                input.headings(), input.bool("bypassCache"), input.enumeration("mode", ChatMode::fromValue));
        chat.validateMode(request.mode(), request.fastMode());
        chat.requireSession(request.sessionId(), null, clientId);
        var cancel = new CancellationToken();
        var emitter = new SseEmitter(120_000L);
        emitter.onCompletion(cancel::cancel);
        emitter.onTimeout(() -> {
            cancel.cancel();
            emitter.complete();
        });
        emitter.onError(error -> cancel.cancel());
        Thread.startVirtualThread(() -> {
            try {
                chat.stream(request, event -> {
                    try {
                        // SSE ignores a single leading space after each field delimiter.
                        emitter.send(SseEmitter.event().name(" " + event.type())
                                .data(" " + json.writeValueAsString(event), MediaType.TEXT_PLAIN));
                    } catch (IOException | IllegalStateException error) {
                        cancel.cancel();
                        throw new CancellationException("SSE client disconnected");
                    }
                }, cancel, clientId);
                emitter.complete();
            } catch (CancellationException ignored) {
                emitter.complete();
            } catch (RuntimeException error) {
                cancel.cancel();
                emitter.complete();
            }
        });
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/event-stream; charset=utf-8"))
                .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-store")
                .header("X-Accel-Buffering", "no").body(emitter);
    }
}
