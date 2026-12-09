package com.ragworkbench;

import com.ragworkbench.mcp.McpStdioStreams;
import com.ragworkbench.mcp.McpStdioBootstrap;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class RagWorkbenchApplication {
    public static void main(String[] args) throws InterruptedException {
        var application = new SpringApplication(RagWorkbenchApplication.class);
        var bootstrap = new McpStdioBootstrap();
        application.addListeners(bootstrap);
        try {
            var context = application.run(args);
            if (!bootstrap.commandMode()) return;
            try (context) {
                var input = McpStdioStreams.activeInput();
                if (input != null && context.containsBean("mcpStdioServerTransportProvider")) {
                    input.startReading();
                    input.await();
                }
            }
        } finally {
            var input = McpStdioStreams.activeInput();
            if (input != null) input.stopReading();
        }
    }
}
