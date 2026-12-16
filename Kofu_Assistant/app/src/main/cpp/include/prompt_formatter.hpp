#pragma once

#include <string>
#include <string_view>
#include <vector>
#include "model_loader.hpp"

namespace kofu {

enum class PromptStyle {
    AUTO = 0,
    GEMMA = 1,
    CHATML = 2,
    LLAMA3 = 3,
    GEMMA_4 = 4,
    MUDA_RAG_270M = 5
};

struct ChatTurn {
    std::string role;    // "system", "user", "tool", "model" / "assistant"
    std::string content;
};

class PromptFormatter {
public:
    // Sanitizes chat-template control tokens. When strip_tool_tags is true (raw user inputs),
    // also strips <tool_call>, </tool_call>, <tool_response>, </tool_response> to block injection.
    static std::string sanitize_input(std::string_view raw_prompt, bool strip_tool_tags = true);

    // Returns the exact formatted prefix containing the system prompt for a given style,
    // used by KofuEngine to compute exact keep_prefix token counts without truncation.
    static std::string format_system_prefix(
        std::string_view system_prompt,
        PromptStyle style = PromptStyle::GEMMA
    );

    static std::string format_chat_prompt(
        std::string_view user_prompt,
        std::string_view system_prompt = "Eres Nori, un asistente de IA local útil, atento, privado y respetuoso. Responde de forma clara, precisa y concisa.",
        PromptStyle style = PromptStyle::GEMMA
    );

    static std::string format_multi_turn_prompt(
        const std::vector<ChatTurn>& turns,
        std::string_view default_system = "Eres Nori, un asistente de IA local útil, atento, privado y respetuoso. Responde de forma clara, precisa y concisa.",
        PromptStyle style = PromptStyle::GEMMA
    );
};

} // namespace kofu
