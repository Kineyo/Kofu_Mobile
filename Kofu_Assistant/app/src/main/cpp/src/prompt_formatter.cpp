#include "prompt_formatter.hpp"

#include <algorithm>
#include <array>
#include <cctype>
#include <sstream>

namespace kofu {

namespace {

bool starts_with_icase(std::string_view haystack, size_t pos, std::string_view needle) {
    if (pos + needle.size() > haystack.size()) return false;
    for (size_t i = 0; i < needle.size(); ++i) {
        const unsigned char a = static_cast<unsigned char>(haystack[pos + i]);
        const unsigned char b = static_cast<unsigned char>(needle[i]);
        if (std::tolower(a) != std::tolower(b)) return false;
    }
    return true;
}

std::string normalize_raw_role(std::string_view role) {
    std::string lower;
    lower.reserve(role.size());
    for (unsigned char c : role) {
        lower.push_back(static_cast<char>(std::tolower(c)));
    }
    if (lower == "assistant" || lower == "model") return "model";
    if (lower == "system") return "system";
    if (lower == "tool") return "tool";
    return "user";
}

} // namespace

std::string PromptFormatter::sanitize_input(std::string_view raw_prompt, bool strip_tool_tags) {
    static constexpr std::array<std::string_view, 20> kControlTokens = {
        "<|start_header_id|>",
        "<|end_header_id|>",
        "<|begin_of_text|>",
        "<|end_of_text|>",
        "<start_of_turn>",
        "<end_of_turn>",
        "<|assistant|>",
        "<|im_start|>",
        "<|im_end|>",
        "<|system|>",
        "<|channel|>",
        "<|channel>",
        "<channel|>",
        "<|eot_id|>",
        "<|user|>",
        "<|turn|>",
        "<|turn>",
        "<turn|>",
        "<bos>",
        "<eos>"
    };

    static constexpr std::array<std::string_view, 4> kToolInjectionTags = {
        "<tool_call>",
        "</tool_call>",
        "<tool_response>",
        "</tool_response>"
    };

    std::string text;
    text.reserve(raw_prompt.size());

    size_t i = 0;
    while (i < raw_prompt.size()) {
        if (raw_prompt[i] == '<') {
            bool matched = false;
            for (const auto token : kControlTokens) {
                if (starts_with_icase(raw_prompt, i, token)) {
                    i += token.size();
                    if ((token == "<turn|>" || token == "<channel|>") &&
                        i < raw_prompt.size() && raw_prompt[i] == '\n') {
                        ++i;
                    }
                    matched = true;
                    break;
                }
            }
            if (!matched && strip_tool_tags) {
                for (const auto tag : kToolInjectionTags) {
                    if (starts_with_icase(raw_prompt, i, tag)) {
                        i += tag.size();
                        matched = true;
                        break;
                    }
                }
            }
            if (matched) continue;
        }
        text.push_back(raw_prompt[i]);
        ++i;
    }

    // Trim leading whitespace
    const size_t first = text.find_first_not_of(" \t\n\r");
    if (first == std::string::npos) return "";

    // Trim trailing whitespace
    const size_t last = text.find_last_not_of(" \t\n\r");
    return text.substr(first, (last - first + 1));
}

std::string PromptFormatter::format_system_prefix(
    std::string_view system_prompt,
    PromptStyle style
) {
    if (style == PromptStyle::MUDA_RAG_270M) return "";
    // System prompts legitimately document <tool_call>/<tool_response> syntax,
    // so only chat-template control tokens are stripped.
    std::string system_msg = sanitize_input(system_prompt, /*strip_tool_tags=*/false);
    if (system_msg.empty()) return "";

    std::ostringstream ss;
    if (style == PromptStyle::GEMMA_4) {
        ss << "<|turn>user\n" << system_msg << "\n\n";
    } else if (style == PromptStyle::GEMMA || style == PromptStyle::AUTO) {
        ss << "<start_of_turn>user\n" << system_msg << "\n\n";
    } else if (style == PromptStyle::CHATML) {
        ss << "<|im_start|>system\n" << system_msg << "<|im_end|>\n";
    } else { // LLAMA3
        ss << "<|begin_of_text|><|start_header_id|>system<|end_header_id|>\n\n"
           << system_msg << "<|eot_id|>";
    }
    return ss.str();
}

std::string PromptFormatter::format_chat_prompt(
    std::string_view user_prompt,
    std::string_view system_prompt,
    PromptStyle style
) {
    std::vector<ChatTurn> turns;
    if (!system_prompt.empty()) {
        turns.push_back({"system", std::string(system_prompt)});
    }
    turns.push_back({"user", std::string(user_prompt)});
    return format_multi_turn_prompt(turns, system_prompt, style);
}

std::string PromptFormatter::format_multi_turn_prompt(
    const std::vector<ChatTurn>& turns,
    std::string_view default_system,
    PromptStyle style
) {
    // Preserve <tool_call>/<tool_response> tags in system instructions.
    std::string system_msg = sanitize_input(default_system, /*strip_tool_tags=*/false);

    // Buscar mensaje system explícito si existe en los turnos
    for (const auto& t : turns) {
        if (normalize_raw_role(t.role) == "system") {
            std::string cleaned_sys = sanitize_input(t.content, /*strip_tool_tags=*/false);
            if (!cleaned_sys.empty()) {
                system_msg = std::move(cleaned_sys);
            }
            break;
        }
    }

    // Normalizar historial:
    // - Sanitizar <tool_call>/<tool_response> SOLO en turnos crudos "user" (nunca en "tool" ni "model").
    // - Mapear "tool" a rol de turno "user" para paridad exacta con Gemma 3 / Gemma 4 Modo Mudo.
    // - Descartar turnos model/assistant antes del primer turno user/tool y fusionar consecutivos del mismo rol.
    std::vector<ChatTurn> normalized;
    normalized.reserve(turns.size());
    bool seen_user = false;

    for (const auto& t : turns) {
        const std::string raw_role = normalize_raw_role(t.role);
        if (raw_role == "system") continue;

        const bool is_raw_user = (raw_role == "user");
        std::string clean = sanitize_input(t.content, /*strip_tool_tags=*/is_raw_user);
        if (clean.empty()) continue;

        const std::string mapped_role = (raw_role == "tool") ? "user" : raw_role;

        if (!seen_user) {
            if (mapped_role != "user") {
                continue; // Ignorar saludos/avisos iniciales del asistente antes del primer turno user
            }
            seen_user = true;
        }

        if (!normalized.empty() && normalized.back().role == mapped_role) {
            normalized.back().content += "\n\n";
            normalized.back().content += clean;
        } else {
            normalized.push_back({mapped_role, std::move(clean)});
        }
    }

    std::ostringstream ss;

    if (normalized.size() == 1 && normalized[0].role == "user") {
        const std::string& single = normalized[0].content;
        const bool is_muda_rag_prompt =
            single.rfind("<ctx>", 0) == 0 &&
            single.find("</ctx>") != std::string::npos &&
            single.find("<q>") != std::string::npos &&
            single.find("</q>") != std::string::npos &&
            single.size() >= 5 &&
            single.compare(single.size() - 5, 5, "<ans>") == 0;
        if (is_muda_rag_prompt) {
            return single;
        }
    }

    if (style == PromptStyle::MUDA_RAG_270M) {
        if (!normalized.empty()) {
            ss << "<ctx>\n</ctx>\n<q>\n" << normalized.back().content << "\n</q>\n<ans>";
        } else {
            ss << "<ctx>\n</ctx>\n<q>\n</q>\n<ans>";
        }
        return ss.str();
    } else if (style == PromptStyle::GEMMA_4) {
        // Paridad exacta Gemma 4 (sin doble <bos>, enable_thinking=False -> sin bloques <|channel>thought)
        bool first_user = true;
        for (const auto& t : normalized) {
            if (t.role == "user") {
                ss << "<|turn>user\n";
                if (first_user && !system_msg.empty()) {
                    ss << system_msg << "\n\n";
                    first_user = false;
                }
                ss << t.content << "<turn|>\n";
            } else {
                ss << "<|turn>model\n" << t.content << "<turn|>\n";
            }
        }
        ss << "<|turn>model\n";
    } else if (style == PromptStyle::GEMMA || style == PromptStyle::AUTO) {
        // Paridad exacta Gemma 3 (sin doble <bos>; llama_tokenize con add_special=true añade <bos> si aplica)
        bool first_user = true;
        for (const auto& t : normalized) {
            if (t.role == "user") {
                ss << "<start_of_turn>user\n";
                if (first_user && !system_msg.empty()) {
                    ss << system_msg << "\n\n";
                    first_user = false;
                }
                ss << t.content << "<end_of_turn>\n";
            } else {
                ss << "<start_of_turn>model\n" << t.content << "<end_of_turn>\n";
            }
        }
        ss << "<start_of_turn>model\n";
    } else if (style == PromptStyle::CHATML) {
        if (!system_msg.empty()) {
            ss << "<|im_start|>system\n" << system_msg << "<|im_end|>\n";
        }
        for (const auto& t : normalized) {
            const std::string role = (t.role == "model") ? "assistant" : t.role;
            ss << "<|im_start|>" << role << "\n" << t.content << "<|im_end|>\n";
        }
        ss << "<|im_start|>assistant\n";
    } else { // LLAMA3
        ss << "<|begin_of_text|>";
        if (!system_msg.empty()) {
            ss << "<|start_header_id|>system<|end_header_id|>\n\n" << system_msg << "<|eot_id|>";
        }
        for (const auto& t : normalized) {
            const std::string role = (t.role == "model") ? "assistant" : t.role;
            ss << "<|start_header_id|>" << role << "<|end_header_id|>\n\n" << t.content << "<|eot_id|>";
        }
        ss << "<|start_header_id|>assistant<|end_header_id|>\n\n";
    }

    return ss.str();
}

} // namespace kofu
