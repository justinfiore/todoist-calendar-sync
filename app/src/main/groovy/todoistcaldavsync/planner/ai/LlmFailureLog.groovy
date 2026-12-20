package todoistcaldavsync.planner.ai

import groovy.json.JsonOutput
import java.nio.charset.StandardCharsets
import java.util.logging.Logger

/** Error-only provider response capture. Never log outbound prompts, headers or credentials. */
final class LlmFailureLog {
    private static final Logger LOG = Logger.getLogger(LlmFailureLog.name)
    static final int MAX_CHARS = 65536

    static void record(LlmRequest request, byte[] body, LlmError error, Integer statusCode) {
        if (body == null || error == null) return
        // Unwrap escaped quotes so credential assignments inside JSON/SSE text are redacted too.
        String response = AiRedactor.redactText(new String(body, StandardCharsets.UTF_8).replace('\\"', '"'), Integer.MAX_VALUE).text
        boolean truncated = response.length() > MAX_CHARS
        // Keep the terminal SSE event, which carries incomplete_details and usage, as well as the beginning.
        if (truncated) response = response.take(MAX_CHARS.intdiv(2)) + '\n[RESPONSE MIDDLE OMITTED]\n' + response.takeRight(MAX_CHARS.intdiv(2))
        LOG.warning('smartplanner llm_failure_response ' + JsonOutput.toJson([
            correlationId: request.correlationId, provider: request.provider, model: request.model,
            errorClass: error.errorClass.name(), reasonCode: error.reasonCode, statusCode: statusCode,
            responseBytes: body.length, captureTruncated: truncated, response: response]))
    }
}
