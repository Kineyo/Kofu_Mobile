#pragma once

#include "model_loader.hpp"
#include "prompt_formatter.hpp"
#include <string>
#include <functional>
#include <memory>
#include <atomic>
#include <mutex>
#include <unordered_map>
#include <vector>
#include <cstdint>

struct llama_model;
struct llama_context;
struct llama_sampler;
struct llama_vocab;
struct llama_adapter_lora;
struct ggml_threadpool;

namespace kofu {

static constexpr int kSlotChat = 0;
static constexpr int kSlotDocument = 1;

enum class HardwareTier {
    NONE = 0,
    NPU = 1,
    GPU = 2,
    CPU = 3
};

enum class PreferredAccelerator {
    AUTO_NPU_GPU_CPU = 0,
    FORCE_NPU = 1,
    FORCE_GPU = 2,
    FORCE_CPU = 3
};

enum class ThermalProfile : int {
    COOL = 0,
    WARM_SUSTAINED = 1,
    HOT_PACING = 2,
    CRITICAL_COOLDOWN = 3
};

struct GenerationConfig {
    float temperature{0.7f};
    float top_p{0.9f};
    float repeat_penalty{1.1f};
    int32_t max_tokens{2048};
    std::string system_prompt{
        "Eres Nori, un asistente de IA local útil, atento, privado y respetuoso. Responde de forma clara, precisa y concisa en español."
    };
    std::string gbnf_grammar{};
    bool swa_full{true};
};

struct BenchmarkStats {
    uint32_t tokens_generated{0};
    double elapsed_seconds{0.0};
    double tokens_per_second{0.0};
    double swap_ms{0.0};
    double ttft_ms{0.0};
    double prefill_tps{0.0};
    double decode_tps{0.0};
    uint32_t kv_reused_tokens{0};
    size_t memory_rss_mb{0};
    size_t rss_anon_mb{0};
    size_t rss_file_mb{0};
    size_t available_ram_mb{0};
    int32_t active_n_ctx{0};
    int active_slot{-1};
    float lora_scale{0.0f};
    int thermal_profile{0};
    bool swa_full{true};
    std::string backend_name{"llama.cpp ARMv8"};
    std::string hardware_tier{"NONE"};
    std::string soc_model{"unknown"};
};

class KofuEngine {
public:
    static KofuEngine& instance();

    // Multi-slot model management (strictly 1 active llama_context* at a time)
    bool load_model_slot(int slot_id, const std::string& filepath);
    bool load_model_fd_slot(int slot_id, int fd, size_t size, const std::string& name);
    bool activate_slot(int slot_id);
    void unload_slot(int slot_id);
    void unload_all();

    bool is_slot_loaded(int slot_id) const;
    int get_active_slot() const;
    std::string get_slot_model_name(int slot_id) const;

    // LoRA hot-swap on top of a loaded base model slot
    bool load_lora_adapter(int slot_id, const std::string& lora_path);
    bool set_lora_scale(int slot_id, float scale);
    void unload_lora_adapter(int slot_id);

    // Backwards-compatible single-slot wrappers (target SLOT_CHAT / active slot)
    bool load_model(const std::string& filepath);
    bool load_model_fd(int fd, size_t size, const std::string& name);
    void unload_model();
    bool is_model_loaded() const;
    std::string get_model_name() const;
    int get_backend_type() const;
    std::string get_active_hardware_tier() const;
    void set_preferred_accelerator(int mode);

    // Thermal & Memory management
    void set_thermal_profile(int level);
    void trim_memory(int level);
    void trim_memory() { trim_memory(15); }
    void clear_kv_cache();

    // Generation configuration
    void set_generation_config(const GenerationConfig& config);
    void set_slot_generation_config(int slot_id, const GenerationConfig& config);

    // Streaming inference (callback receives valid UTF-8 byte chunks)
    void generate_stream(
        const std::string& prompt,
        const std::function<void(const std::string&)>& token_callback
    );

    void generate_stream_history(
        const std::vector<ChatTurn>& history,
        const std::function<void(const std::string&)>& token_callback
    );

    void generate_stream_slot(
        int slot_id,
        const std::vector<ChatTurn>& history,
        const std::string& gbnf_grammar_override,
        const std::function<void(const std::string&)>& token_callback
    );

    void cancel_generation();
    std::string get_stats_json() const;

    static size_t get_process_rss_mb();
    static size_t get_process_rss_anon_mb();
    static size_t get_process_rss_file_mb();
    static size_t get_available_ram_mb();

private:
    struct ModelSlot {
        int slot_id{0};
        llama_model* model{nullptr};
        llama_adapter_lora* lora_adapter{nullptr};
        std::string lora_path;
        float lora_scale{0.0f};
        float applied_lora_scale{-1.0f};
        std::string loaded_path;
        std::string model_name;
        int owned_fd{-1};
        HardwareTier tier{HardwareTier::NONE};
        GenerationConfig config{};
        bool has_custom_config{false};
    };

    KofuEngine();
    ~KofuEngine();

    KofuEngine(const KofuEngine&) = delete;
    KofuEngine& operator=(const KofuEngine&) = delete;

    void detect_snapdragon_topology();
    bool load_model_slot_locked(int slot_id, const std::string& source_path, const std::string& display_name, int owned_fd);
    bool activate_slot_locked(int slot_id, bool measure_swap);
    bool apply_lora_locked(ModelSlot& slot);
    void unload_slot_locked(int slot_id);
    void unload_all_locked();
    void destroy_active_context_locked();
    void free_threadpools_locked();
    void rebuild_threadpools_locked();
    void pause_threadpools_locked();
    void resume_threadpools_locked();
    llama_context* init_context_with_fallback_locked(llama_model* model, HardwareTier tier, bool swa_full);

    void generate_stream_history_locked(
        ModelSlot& slot,
        const std::vector<ChatTurn>& history,
        const std::string& gbnf_grammar_override,
        const std::function<void(const std::string&)>& token_callback
    );

    mutable std::mutex engine_mutex_;
    mutable std::mutex stats_mutex_;
    std::unique_ptr<ModelLoader> loader_;

    // Multi-slot map + single active llama_context*
    std::unordered_map<int, ModelSlot> slots_;
    int active_slot_id_{-1};
    llama_context* lctx_{nullptr};
    bool active_ctx_swa_full_{true};

    // Dual threadpools (decode + batch/prefill) paused when idle
    ggml_threadpool* threadpool_{nullptr};
    ggml_threadpool* threadpool_batch_{nullptr};
    std::atomic<int> thermal_profile_{0};
    std::atomic<bool> threadpools_dirty_{false};
    std::atomic<int> prefill_batch_cap_override_{0}; // 0 = follow thermal profile
    std::atomic<bool> pending_kv_trim_{false};

    // 3-cluster CPU topology (Little / Performance / Prime)
    std::string soc_model_{"Android Edge"};
    std::vector<int> little_core_ids_;
    std::vector<int> perf_core_ids_;
    std::vector<int> prime_core_ids_;
    bool has_dotprod_{false};
    bool has_fp16_{false};
    bool has_i8mm_{false};

    HardwareTier active_tier_{HardwareTier::NONE};
    PreferredAccelerator preferred_accelerator_{PreferredAccelerator::AUTO_NPU_GPU_CPU};

    GenerationConfig default_gen_config_{};
    std::vector<int32_t> kv_cache_tokens_;

    std::atomic<bool> is_model_loaded_{false};
    std::atomic<bool> is_generating_{false};
    std::atomic<bool> is_cancelled_{false};

    BenchmarkStats last_stats_{};
};

} // namespace kofu
