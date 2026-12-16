#include "kofu_engine.hpp"
#include "prompt_formatter.hpp"

#include "llama.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"

#include <android/log.h>
#include <sys/system_properties.h>
#include <sys/auxv.h>
#include <unistd.h>
#include <chrono>
#include <thread>
#include <sstream>
#include <fstream>
#include <vector>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <ctime>

#if defined(__aarch64__)
#include <asm/hwcap.h>
#endif

#define TAG "KofuEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#ifndef KOFU_SILICON_TIER_STR
#define KOFU_SILICON_TIER_STR "5NM"
#endif

#ifndef KOFU_ARM_ARCH_STR
#define KOFU_ARM_ARCH_STR "armv8.2-a+dotprod+fp16"
#endif

namespace {

// Android ComponentCallbacks2 trim memory constants
constexpr int kTrimRunningModerate = 5;
constexpr int kTrimRunningLow = 10;
constexpr int kTrimRunningCritical = 15;
constexpr int kTrimUiHidden = 20;
constexpr int kTrimBackground = 40;
constexpr int kTrimModerate = 60;
constexpr int kTrimComplete = 80;

size_t count_incomplete_utf8_trailing_bytes(const std::string& s) {
    if (s.empty()) return 0;
    size_t len = s.length();
    for (size_t i = 1; i <= 4 && i <= len; ++i) {
        unsigned char c = static_cast<unsigned char>(s[len - i]);
        if ((c & 0x80) == 0x00) {
            return 0;
        } else if ((c & 0xC0) == 0x80) {
            continue;
        } else if ((c & 0xE0) == 0xC0) {
            return (i < 2) ? i : 0;
        } else if ((c & 0xF0) == 0xE0) {
            return (i < 3) ? i : 0;
        } else if ((c & 0xF8) == 0xF0) {
            return (i < 4) ? i : 0;
        } else {
            return 0;
        }
    }
    return 0;
}

std::string read_sys_prop(const char* key) {
    char val[PROP_VALUE_MAX] = {0};
    int len = __system_property_get(key, val);
    if (len > 0) {
        return std::string(val, static_cast<size_t>(len));
    }
    return "";
}

bool contains_icase(const char* haystack, const char* needle) {
    if (!haystack || !needle) return false;
    std::string h(haystack);
    std::string n(needle);
    std::transform(h.begin(), h.end(), h.begin(), ::tolower);
    std::transform(n.begin(), n.end(), n.begin(), ::tolower);
    return h.find(n) != std::string::npos;
}

const char* tier_to_cstr(kofu::HardwareTier tier) {
    switch (tier) {
        case kofu::HardwareTier::NPU: return "NPU";
        case kofu::HardwareTier::GPU: return "GPU";
        case kofu::HardwareTier::CPU: return "CPU";
        default: return "NONE";
    }
}

std::string json_escape(const std::string& input) {
    std::string out;
    out.reserve(input.size() + 8);
    for (char c : input) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (static_cast<unsigned char>(c) >= 0x20) {
                    out.push_back(c);
                }
                break;
        }
    }
    return out;
}

size_t read_proc_self_status_kb(const char* field_prefix) {
    std::ifstream status("/proc/self/status");
    if (!status.is_open()) return 0;
    std::string line;
    const size_t prefix_len = std::strlen(field_prefix);
    while (std::getline(status, line)) {
        if (line.size() > prefix_len && line.compare(0, prefix_len, field_prefix) == 0) {
            std::istringstream iss(line.substr(prefix_len));
            size_t value_kb = 0;
            if (iss >> value_kb) {
                return value_kb;
            }
            break;
        }
    }
    return 0;
}

std::vector<llama_token> tokenize_string(const llama_vocab* vocab, const std::string& text, bool add_special) {
    if (!vocab || text.empty()) return {};
    std::vector<llama_token> tokens(text.size() + 64);
    int32_t n = llama_tokenize(
        vocab,
        text.c_str(),
        static_cast<int32_t>(text.length()),
        tokens.data(),
        static_cast<int32_t>(tokens.size()),
        add_special,
        true
    );
    if (n < 0) {
        tokens.resize(static_cast<size_t>(-n));
        n = llama_tokenize(
            vocab,
            text.c_str(),
            static_cast<int32_t>(text.length()),
            tokens.data(),
            static_cast<int32_t>(tokens.size()),
            add_special,
            true
        );
    }
    if (n <= 0) return {};
    tokens.resize(static_cast<size_t>(n));
    return tokens;
}

} // namespace

namespace kofu {

KofuEngine& KofuEngine::instance() {
    static KofuEngine engine;
    return engine;
}

KofuEngine::KofuEngine() : loader_(std::make_unique<ModelLoader>()) {
    ggml_backend_load_all();
    detect_snapdragon_topology();
    LOGI("KofuEngine Nori v3 inicializado | SoC: %s | Little=%zu Perf=%zu Prime=%zu | RAM libre: %zu MB",
         soc_model_.c_str(),
         little_core_ids_.size(),
         perf_core_ids_.size(),
         prime_core_ids_.size(),
         get_available_ram_mb());
}

KofuEngine::~KofuEngine() {
    unload_all();
}

void KofuEngine::detect_snapdragon_topology() {
    std::string soc = read_sys_prop("ro.soc.model");
    std::string platform = read_sys_prop("ro.board.platform");
    std::string mfg = read_sys_prop("ro.soc.manufacturer");
    if (!soc.empty()) {
        soc_model_ = mfg.empty() ? soc : (mfg + " " + soc);
        if (!platform.empty()) soc_model_ += " (" + platform + ")";
    } else if (!platform.empty()) {
        soc_model_ = platform;
    } else {
        soc_model_ = "ARM64 Edge";
    }

#if defined(__aarch64__)
    const unsigned long hwcap = getauxval(AT_HWCAP);
    const unsigned long hwcap2 = getauxval(AT_HWCAP2);
#ifdef HWCAP_ASIMDDP
    has_dotprod_ = (hwcap & HWCAP_ASIMDDP) != 0;
#endif
#ifdef HWCAP_FPHP
    has_fp16_ = (hwcap & HWCAP_FPHP) != 0;
#endif
#ifdef HWCAP2_I8MM
    has_i8mm_ = (hwcap2 & HWCAP2_I8MM) != 0;
#endif
#endif

    unsigned int total_cores = std::thread::hardware_concurrency();
    if (total_cores == 0) total_cores = 8;

    std::vector<std::pair<int, long>> core_freqs;
    for (unsigned int cpu = 0; cpu < total_cores && cpu < 16; ++cpu) {
        std::string path = "/sys/devices/system/cpu/cpu" + std::to_string(cpu) + "/cpufreq/cpuinfo_max_freq";
        std::ifstream f(path);
        long freq = 0;
        if (f.is_open() && (f >> freq) && freq > 0) {
            core_freqs.push_back({static_cast<int>(cpu), freq});
        }
    }

    little_core_ids_.clear();
    perf_core_ids_.clear();
    prime_core_ids_.clear();

    if (!core_freqs.empty()) {
        // Agrupar frecuencias únicas con tolerancia de 3% para separar 3 clústeres reales:
        // Little (eficiencia) / Performance (sostenido) / Prime (pico térmico).
        std::vector<long> sorted_freqs;
        sorted_freqs.reserve(core_freqs.size());
        for (const auto& [id, freq] : core_freqs) {
            (void)id;
            sorted_freqs.push_back(freq);
        }
        std::sort(sorted_freqs.begin(), sorted_freqs.end());

        std::vector<long> tiers;
        for (long f : sorted_freqs) {
            if (tiers.empty() || (f - tiers.back()) > (tiers.back() / 33)) {
                tiers.push_back(f);
            }
        }

        auto assign_tier_idx = [&](long freq) -> size_t {
            size_t best_idx = 0;
            long best_diff = std::abs(freq - tiers[0]);
            for (size_t i = 1; i < tiers.size(); ++i) {
                long diff = std::abs(freq - tiers[i]);
                if (diff < best_diff) {
                    best_diff = diff;
                    best_idx = i;
                }
            }
            return best_idx;
        };

        if (tiers.size() >= 3) {
            const size_t prime_tier = tiers.size() - 1;
            for (const auto& [id, freq] : core_freqs) {
                const size_t t = assign_tier_idx(freq);
                if (t == 0) {
                    little_core_ids_.push_back(id);
                } else if (t == prime_tier) {
                    prime_core_ids_.push_back(id);
                } else {
                    perf_core_ids_.push_back(id);
                }
            }
        } else if (tiers.size() == 2) {
            for (const auto& [id, freq] : core_freqs) {
                const size_t t = assign_tier_idx(freq);
                if (t == 0) {
                    little_core_ids_.push_back(id);
                } else {
                    perf_core_ids_.push_back(id);
                }
            }
        } else {
            for (const auto& [id, freq] : core_freqs) {
                (void)freq;
                perf_core_ids_.push_back(id);
            }
        }
    }

    // Fallback seguro si sysfs no está accesible (emulador / SELinux restrictivo)
    if (little_core_ids_.empty() && perf_core_ids_.empty() && prime_core_ids_.empty()) {
        for (unsigned int cpu = 0; cpu < total_cores && cpu < 16; ++cpu) {
            perf_core_ids_.push_back(static_cast<int>(cpu));
        }
    }

    LOGI("Topología CPU (3 clústeres): dotprod=%d fp16=%d i8mm=%d | Little=%zu Perf=%zu Prime=%zu",
         has_dotprod_ ? 1 : 0, has_fp16_ ? 1 : 0, has_i8mm_ ? 1 : 0,
         little_core_ids_.size(), perf_core_ids_.size(), prime_core_ids_.size());
}

size_t KofuEngine::get_process_rss_mb() {
    std::ifstream statm("/proc/self/statm");
    if (!statm.is_open()) return 0;
    size_t size = 0, resident = 0;
    statm >> size >> resident;
    long page_size_kb = sysconf(_SC_PAGESIZE) / 1024;
    if (page_size_kb <= 0) page_size_kb = 4;
    return (resident * static_cast<size_t>(page_size_kb)) / 1024;
}

size_t KofuEngine::get_process_rss_anon_mb() {
    return read_proc_self_status_kb("RssAnon:") / 1024;
}

size_t KofuEngine::get_process_rss_file_mb() {
    return read_proc_self_status_kb("RssFile:") / 1024;
}

size_t KofuEngine::get_available_ram_mb() {
    std::ifstream meminfo("/proc/meminfo");
    if (!meminfo.is_open()) return 2048;
    std::string key;
    size_t value_kb = 0;
    std::string unit;
    while (meminfo >> key >> value_kb >> unit) {
        if (key == "MemAvailable:") {
            return value_kb / 1024;
        }
    }
    return 1536;
}

void KofuEngine::free_threadpools_locked() {
    if (lctx_) {
        llama_detach_threadpool(lctx_);
    }
    if (threadpool_) {
        ggml_threadpool_free(threadpool_);
        threadpool_ = nullptr;
    }
    if (threadpool_batch_) {
        ggml_threadpool_free(threadpool_batch_);
        threadpool_batch_ = nullptr;
    }
}

void KofuEngine::pause_threadpools_locked() {
    if (threadpool_) {
        ggml_threadpool_pause(threadpool_);
    }
    if (threadpool_batch_) {
        ggml_threadpool_pause(threadpool_batch_);
    }
}

void KofuEngine::resume_threadpools_locked() {
    if (threadpool_) {
        ggml_threadpool_resume(threadpool_);
    }
    if (threadpool_batch_) {
        ggml_threadpool_resume(threadpool_batch_);
    }
}

void KofuEngine::rebuild_threadpools_locked() {
    free_threadpools_locked();
    threadpools_dirty_.store(false);
    if (!lctx_) return;

    const std::string silicon_tier = KOFU_SILICON_TIER_STR;
    const bool is_frontier = (silicon_tier == "FRONTIER");
    const int profile = std::clamp(thermal_profile_.load(), 0, 3);

    // Selección de núcleos por perfil térmico (Plan Sección 6.2):
    // 0 COOL: perf + prime (hasta 4 hilos, 6 en Frontier), poll=10, PRIO_NORMAL
    // 1 WARM_SUSTAINED: solo perf (sin Prime, hasta 3 hilos), poll=5, PRIO_NORMAL
    // 2 HOT_PACING: solo perf (sin Prime, hasta 2 hilos), poll=0, PRIO_NORMAL
    // 3 CRITICAL_COOLDOWN: solo perf/little (hasta 2 hilos), poll=0, PRIO_LOW
    std::vector<int> allowed_decode_cores;
    int max_decode_threads = 4;
    uint32_t poll_level = 10;
    enum ggml_sched_priority sched_prio = GGML_SCHED_PRIO_NORMAL;

    if (profile == static_cast<int>(ThermalProfile::COOL)) {
        allowed_decode_cores = perf_core_ids_;
        allowed_decode_cores.insert(allowed_decode_cores.end(), prime_core_ids_.begin(), prime_core_ids_.end());
        max_decode_threads = is_frontier ? 6 : 4;
        poll_level = 10;
        sched_prio = GGML_SCHED_PRIO_NORMAL;
    } else if (profile == static_cast<int>(ThermalProfile::WARM_SUSTAINED)) {
        allowed_decode_cores = perf_core_ids_;
        max_decode_threads = 3;
        poll_level = 5;
        sched_prio = GGML_SCHED_PRIO_NORMAL;
    } else if (profile == static_cast<int>(ThermalProfile::HOT_PACING)) {
        allowed_decode_cores = perf_core_ids_;
        max_decode_threads = 2;
        poll_level = 0;
        sched_prio = GGML_SCHED_PRIO_NORMAL;
    } else { // CRITICAL_COOLDOWN
        allowed_decode_cores = perf_core_ids_;
        max_decode_threads = 2;
        poll_level = 0;
        sched_prio = GGML_SCHED_PRIO_LOW;
    }

    if (allowed_decode_cores.empty()) {
        allowed_decode_cores = !little_core_ids_.empty() ? little_core_ids_ : prime_core_ids_;
    }

    int n_decode = static_cast<int>(std::min<size_t>(
        static_cast<size_t>(max_decode_threads),
        std::max<size_t>(1, allowed_decode_cores.size())
    ));

    // Batch/prefill threadpool: mismo conjunto térmico (excluye Prime si profile >= 1),
    // pudiendo aprovechar hasta n_decode hilos sin saturar el núcleo Prime.
    std::vector<int> allowed_batch_cores = allowed_decode_cores;
    int n_batch = n_decode;
    if (profile == static_cast<int>(ThermalProfile::COOL) && !little_core_ids_.empty()) {
        const int batch_cap = is_frontier ? 6 : 4;
        if (static_cast<int>(allowed_batch_cores.size()) < batch_cap) {
            allowed_batch_cores.insert(allowed_batch_cores.end(), little_core_ids_.begin(), little_core_ids_.end());
        }
        n_batch = static_cast<int>(std::min<size_t>(
            static_cast<size_t>(batch_cap),
            std::max<size_t>(1, allowed_batch_cores.size())
        ));
    }

    auto make_pool = [&](int n_threads, const std::vector<int>& cores) -> ggml_threadpool* {
        struct ggml_threadpool_params tp = ggml_threadpool_params_default(n_threads);
        std::memset(tp.cpumask, 0, sizeof(tp.cpumask));
        for (int core_id : cores) {
            if (core_id >= 0 && core_id < GGML_MAX_N_THREADS) {
                tp.cpumask[core_id] = true;
            }
        }
        tp.strict_cpu = false; // Permite balanceo EAS dentro del clúster permitido sin hot-spot en Prime
        tp.prio = sched_prio;
        tp.poll = poll_level;
        tp.paused = true; // Inicia pausado (0% CPU en reposo)
        return ggml_threadpool_new(&tp);
    };

    threadpool_ = make_pool(n_decode, allowed_decode_cores);
    threadpool_batch_ = make_pool(n_batch, allowed_batch_cores);

    if (threadpool_ && threadpool_batch_) {
        llama_attach_threadpool(lctx_, threadpool_, threadpool_batch_);
        llama_set_n_threads(lctx_, n_decode, n_batch);
    } else if (threadpool_) {
        llama_attach_threadpool(lctx_, threadpool_, threadpool_);
        llama_set_n_threads(lctx_, n_decode, n_decode);
    }

    LOGI("Threadpools configurados (perfil=%d): decode=%d hilos, batch=%d hilos, poll=%u, prio=%d, prime_enabled=%d",
         profile, n_decode, n_batch, poll_level, static_cast<int>(sched_prio),
         (profile == 0 && !prime_core_ids_.empty()) ? 1 : 0);
}

void KofuEngine::destroy_active_context_locked() {
    free_threadpools_locked();
    if (lctx_) {
        llama_free(lctx_);
        lctx_ = nullptr;
    }
    kv_cache_tokens_.clear();
    if (active_slot_id_ >= 0) {
        auto it = slots_.find(active_slot_id_);
        if (it != slots_.end()) {
            it->second.applied_lora_scale = -1.0f;
        }
    }
    active_slot_id_ = -1;
    active_tier_ = HardwareTier::NONE;
}

llama_context* KofuEngine::init_context_with_fallback_locked(llama_model* model, HardwareTier tier, bool swa_full) {
    if (!model) return nullptr;

    const std::string silicon_tier = KOFU_SILICON_TIER_STR;
    const bool is_7nm = (silicon_tier == "7NM");
    const bool is_frontier = (silicon_tier == "FRONTIER");

    const size_t avail_mb = get_available_ram_mb();
    std::vector<uint32_t> ctx_candidates;
    if (is_7nm) {
        ctx_candidates = (avail_mb >= 1000) ? std::vector<uint32_t>{1024u, 512u} : std::vector<uint32_t>{512u};
    } else if (is_frontier) {
        ctx_candidates = (avail_mb >= 2500) ? std::vector<uint32_t>{4096u, 2048u, 1024u} : std::vector<uint32_t>{2048u, 1024u};
    } else {
        if (avail_mb >= 2500) {
            ctx_candidates = {4096u, 2048u, 1024u};
        } else if (avail_mb >= 1400) {
            ctx_candidates = {2048u, 1024u};
        } else {
            ctx_candidates = {1024u};
        }
    }

    const uint32_t batch_size = is_7nm ? 128u : (is_frontier ? 512u : 512u);
    const uint32_t ubatch_size = is_7nm ? 64u : 128u;
    const int32_t default_threads = is_frontier ? 4 : 3;

    // Prioridad KV cache: Q8_0/Q8_0 (con Flash Attention) -> Q8_0/F16 -> F16/F16
    struct KvAttempt {
        enum ggml_type type_k;
        enum ggml_type type_v;
        enum llama_flash_attn_type fa_type;
        const char* label;
    };
    const KvAttempt kv_attempts[] = {
        { GGML_TYPE_Q8_0, GGML_TYPE_Q8_0, LLAMA_FLASH_ATTN_TYPE_ENABLED, "Q8_0/Q8_0+FA" },
        { GGML_TYPE_Q8_0, GGML_TYPE_F16,  LLAMA_FLASH_ATTN_TYPE_AUTO,    "Q8_0/F16" },
        { GGML_TYPE_F16,  GGML_TYPE_F16,  LLAMA_FLASH_ATTN_TYPE_AUTO,    "F16/F16" }
    };

    for (uint32_t ctx_size : ctx_candidates) {
        for (const auto& kv : kv_attempts) {
            llama_context_params cparams = llama_context_default_params();
            cparams.n_ctx = ctx_size;
            cparams.n_batch = batch_size;
            cparams.n_ubatch = ubatch_size;
            cparams.n_threads = default_threads;
            cparams.n_threads_batch = default_threads;
            cparams.type_k = kv.type_k;
            cparams.type_v = kv.type_v;
            cparams.swa_full = swa_full;
            cparams.flash_attn_type = kv.fa_type;
            cparams.offload_kqv = (tier != HardwareTier::CPU);
            cparams.op_offload = (tier != HardwareTier::CPU);

            llama_context* ctx = llama_init_from_model(model, cparams);
            if (ctx) {
                active_ctx_swa_full_ = swa_full;
                {
                    std::lock_guard<std::mutex> s_lock(stats_mutex_);
                    last_stats_.active_n_ctx = static_cast<int32_t>(ctx_size);
                    last_stats_.available_ram_mb = avail_mb;
                    last_stats_.soc_model = soc_model_;
                    last_stats_.swa_full = swa_full;
                }
                LOGI("Contexto creado (%s): n_ctx=%u, kv=%s, swa_full=%d, availRAM=%zu MB",
                     tier_to_cstr(tier), ctx_size, kv.label, swa_full ? 1 : 0, avail_mb);
                return ctx;
            }
        }
        LOGW("Fallo al reservar n_ctx=%u en %s (RAM disp=%zu MB), degradando contexto...",
             ctx_size, tier_to_cstr(tier), avail_mb);
    }
    return nullptr;
}

bool KofuEngine::apply_lora_locked(ModelSlot& slot) {
    if (!lctx_ || active_slot_id_ != slot.slot_id) return false;

    const float desired = (slot.lora_adapter && slot.lora_scale > 0.0f) ? slot.lora_scale : 0.0f;
    if (std::fabs(slot.applied_lora_scale - desired) <= 1e-4f) {
        return true;
    }

    int32_t rc = 0;
    if (desired <= 0.0f || !slot.lora_adapter) {
        rc = llama_set_adapters_lora(lctx_, nullptr, 0, nullptr);
    } else {
        llama_adapter_lora* adapters[1] = { slot.lora_adapter };
        float scales[1] = { desired };
        rc = llama_set_adapters_lora(lctx_, adapters, 1, scales);
    }

    if (rc != 0) {
        LOGE("llama_set_adapters_lora falló (slot=%d, scale=%.2f, rc=%d)", slot.slot_id, desired, rc);
        return false;
    }

    // Cambiar adaptador LoRA invalida el KV cache previo
    llama_memory_t mem = llama_get_memory(lctx_);
    if (mem) {
        llama_memory_clear(mem, true);
    }
    kv_cache_tokens_.clear();
    slot.applied_lora_scale = desired;

    {
        std::lock_guard<std::mutex> s_lock(stats_mutex_);
        last_stats_.lora_scale = desired;
    }

    LOGI("LoRA aplicado en slot=%d (scale=%.2f, KV cache limpiado)", slot.slot_id, desired);
    return true;
}

bool KofuEngine::activate_slot_locked(int slot_id, bool measure_swap) {
    auto it = slots_.find(slot_id);
    if (it == slots_.end() || !it->second.model) {
        LOGE("activate_slot(%d) falló: slot no cargado", slot_id);
        return false;
    }

    ModelSlot& slot = it->second;
    const GenerationConfig& effective_cfg = slot.has_custom_config ? slot.config : default_gen_config_;

    if (active_slot_id_ == slot_id && lctx_ != nullptr && active_ctx_swa_full_ == effective_cfg.swa_full) {
        if (threadpools_dirty_.load()) {
            rebuild_threadpools_locked();
        }
        apply_lora_locked(slot);
        if (measure_swap) {
            std::lock_guard<std::mutex> s_lock(stats_mutex_);
            last_stats_.swap_ms = 0.0;
            last_stats_.active_slot = slot_id;
        }
        return true;
    }

    auto t0 = std::chrono::steady_clock::now();

    // Garantizar estrictamente 1 solo llama_context* activo en todo momento
    destroy_active_context_locked();

    llama_context* new_ctx = init_context_with_fallback_locked(slot.model, slot.tier, effective_cfg.swa_full);
    if (!new_ctx) {
        LOGE("Fallo inicializando llama_context para slot %d (%s)", slot_id, slot.model_name.c_str());
        return false;
    }

    lctx_ = new_ctx;
    active_slot_id_ = slot_id;
    active_tier_ = slot.tier;
    slot.applied_lora_scale = -1.0f;

    rebuild_threadpools_locked();
    apply_lora_locked(slot);

    auto t1 = std::chrono::steady_clock::now();
    const double swap_ms = std::chrono::duration<double, std::milli>(t1 - t0).count();

    std::string hw_desc = std::string("llama.cpp ") + tier_to_cstr(slot.tier) + " (" + soc_model_ + ")";
    {
        std::lock_guard<std::mutex> s_lock(stats_mutex_);
        last_stats_.active_slot = slot_id;
        last_stats_.hardware_tier = tier_to_cstr(slot.tier);
        last_stats_.backend_name = hw_desc;
        last_stats_.soc_model = soc_model_;
        last_stats_.lora_scale = (slot.lora_adapter && slot.lora_scale > 0.0f) ? slot.lora_scale : 0.0f;
        if (measure_swap) {
            last_stats_.swap_ms = swap_ms;
        }
    }

    LOGI("Slot %d activado (%s) en %.1f ms | tier=%s", slot_id, slot.model_name.c_str(), swap_ms, tier_to_cstr(slot.tier));
    return true;
}

bool KofuEngine::load_model_slot_locked(
    int slot_id,
    const std::string& source_path,
    const std::string& display_name,
    int owned_fd
) {
    auto t0 = std::chrono::steady_clock::now();

    // Liberar primero cualquier modelo previo en ESTE slot y el contexto activo para evitar pico 2x RAM
    unload_slot_locked(slot_id);
    destroy_active_context_locked();

    // Clasificar dispositivos ggml registrados en tiempo de ejecución
    std::vector<ggml_backend_dev_t> npu_devs;
    std::vector<ggml_backend_dev_t> gpu_devs;
    ggml_backend_dev_t cpu_dev = nullptr;

    const size_t dev_count = ggml_backend_dev_count();
    for (size_t i = 0; i < dev_count; ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        if (!dev) continue;
        ggml_backend_dev_props props{};
        ggml_backend_dev_get_props(dev, &props);
        const char* reg_name = ggml_backend_reg_name(ggml_backend_dev_backend_reg(dev));

        const bool is_hexagon = (reg_name && std::strcmp(reg_name, "HTP") == 0) ||
            contains_icase(props.name, "Hexagon") ||
            contains_icase(props.description, "Hexagon");

        if (is_hexagon || props.type == GGML_BACKEND_DEVICE_TYPE_ACCEL) {
            npu_devs.push_back(dev);
        } else if (props.type == GGML_BACKEND_DEVICE_TYPE_GPU || props.type == GGML_BACKEND_DEVICE_TYPE_IGPU) {
            gpu_devs.push_back(dev);
        } else if (props.type == GGML_BACKEND_DEVICE_TYPE_CPU && !cpu_dev) {
            cpu_dev = dev;
        }
    }

    std::vector<HardwareTier> tier_order;
    switch (preferred_accelerator_) {
        case PreferredAccelerator::FORCE_NPU:
            tier_order = {HardwareTier::NPU, HardwareTier::CPU};
            break;
        case PreferredAccelerator::FORCE_GPU:
            tier_order = {HardwareTier::GPU, HardwareTier::CPU};
            break;
        case PreferredAccelerator::FORCE_CPU:
            tier_order = {HardwareTier::CPU};
            break;
        case PreferredAccelerator::AUTO_NPU_GPU_CPU:
        default:
            tier_order = {HardwareTier::NPU, HardwareTier::GPU, HardwareTier::CPU};
            break;
    }

    const size_t avail_mb = get_available_ram_mb();
    const bool low_ram_device = (avail_mb < 2500);

    for (HardwareTier tier : tier_order) {
        std::vector<ggml_backend_dev_t> selected_devs;
        if (tier == HardwareTier::NPU) {
            if (npu_devs.empty()) continue;
            selected_devs.push_back(npu_devs.front());
            if (cpu_dev) selected_devs.push_back(cpu_dev);
            selected_devs.push_back(nullptr);
        } else if (tier == HardwareTier::GPU) {
            if (gpu_devs.empty()) continue;
            selected_devs.push_back(gpu_devs.front());
            if (cpu_dev) selected_devs.push_back(cpu_dev);
            selected_devs.push_back(nullptr);
        } else {
            if (cpu_dev) {
                selected_devs.push_back(cpu_dev);
                selected_devs.push_back(nullptr);
            }
        }

        llama_model_params mparams = llama_model_default_params();
        mparams.devices = selected_devs.empty() ? nullptr : selected_devs.data();
        mparams.n_gpu_layers = (tier == HardwareTier::CPU) ? 0 : -1;
        mparams.load_mode = (tier == HardwareTier::CPU) ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_AUTO;
        if (low_ram_device) {
            // Evitar repacking en RAM extra cuando MemAvailable < 2.5 GB (Plan Sección 6.1 #4)
            mparams.use_extra_bufts = false;
        }

        llama_model* candidate_model = llama_model_load_from_file(source_path.c_str(), mparams);
        if (!candidate_model) {
            LOGW("Fallo cargando modelo en tier %s (slot=%d), intentando siguiente nivel...", tier_to_cstr(tier), slot_id);
            continue;
        }

        ModelSlot slot;
        slot.slot_id = slot_id;
        slot.model = candidate_model;
        slot.loaded_path = source_path;
        slot.model_name = display_name;
        slot.owned_fd = owned_fd;
        slot.tier = tier;
        slot.config = default_gen_config_;
        slot.has_custom_config = false;

        slots_[slot_id] = std::move(slot);

        if (!activate_slot_locked(slot_id, /*measure_swap=*/false)) {
            LOGW("Fallo inicializando contexto en tier %s (slot=%d), liberando y degradando...", tier_to_cstr(tier), slot_id);
            auto it = slots_.find(slot_id);
            if (it != slots_.end()) {
                if (it->second.model) llama_model_free(it->second.model);
                slots_.erase(it);
            }
            continue;
        }

        is_model_loaded_.store(!slots_.empty());

        auto t1 = std::chrono::steady_clock::now();
        const double load_ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
        {
            std::lock_guard<std::mutex> s_lock(stats_mutex_);
            last_stats_.swap_ms = load_ms;
            last_stats_.memory_rss_mb = get_process_rss_mb();
            last_stats_.rss_anon_mb = get_process_rss_anon_mb();
            last_stats_.rss_file_mb = get_process_rss_file_mb();
            last_stats_.available_ram_mb = get_available_ram_mb();
        }

        LOGI("Modelo cargado en slot %d | Tier %s | %s | %.1f ms | RssAnon=%zu MB RssFile=%zu MB",
             slot_id, tier_to_cstr(tier), display_name.c_str(), load_ms,
             get_process_rss_anon_mb(), get_process_rss_file_mb());
        return true;
    }

    if (owned_fd >= 0) {
        close(owned_fd);
    }
    return false;
}

void KofuEngine::unload_slot_locked(int slot_id) {
    auto it = slots_.find(slot_id);
    if (it == slots_.end()) return;

    if (active_slot_id_ == slot_id) {
        destroy_active_context_locked();
    }

    if (it->second.lora_adapter) {
        llama_adapter_lora_free(it->second.lora_adapter);
        it->second.lora_adapter = nullptr;
    }
    if (it->second.model) {
        llama_model_free(it->second.model);
        it->second.model = nullptr;
    }
    if (it->second.owned_fd >= 0) {
        close(it->second.owned_fd);
        it->second.owned_fd = -1;
    }
    slots_.erase(it);
    is_model_loaded_.store(!slots_.empty());

    if (slots_.empty()) {
        std::lock_guard<std::mutex> s_lock(stats_mutex_);
        last_stats_.hardware_tier = "NONE";
        last_stats_.active_slot = -1;
        last_stats_.lora_scale = 0.0f;
    }
}

void KofuEngine::unload_all_locked() {
    cancel_generation();
    destroy_active_context_locked();
    for (auto& [id, slot] : slots_) {
        (void)id;
        if (slot.lora_adapter) {
            llama_adapter_lora_free(slot.lora_adapter);
            slot.lora_adapter = nullptr;
        }
        if (slot.model) {
            llama_model_free(slot.model);
            slot.model = nullptr;
        }
        if (slot.owned_fd >= 0) {
            close(slot.owned_fd);
            slot.owned_fd = -1;
        }
    }
    slots_.clear();
    if (loader_) {
        loader_->unload();
    }
    is_model_loaded_.store(false);
    {
        std::lock_guard<std::mutex> s_lock(stats_mutex_);
        last_stats_.hardware_tier = "NONE";
        last_stats_.active_slot = -1;
        last_stats_.lora_scale = 0.0f;
    }
}

bool KofuEngine::load_model_slot(int slot_id, const std::string& filepath) {
    cancel_generation();
    std::lock_guard<std::mutex> lock(engine_mutex_);

    if (!loader_->load(filepath)) {
        LOGE("Fallo en validación binaria para: %s", filepath.c_str());
        return false;
    }
    if (loader_->get_metadata().format != ModelFormat::GGUF) {
        LOGE("Formato no-GGUF (%d) rechazado por motor llama.cpp (use LiteRtLmEngine para .litertlm/.task): %s",
             static_cast<int>(loader_->get_metadata().format), filepath.c_str());
        loader_->unload();
        return false;
    }

    const std::string display_name = loader_->get_metadata().filename;
    if (!load_model_slot_locked(slot_id, filepath, display_name, -1)) {
        LOGE("Fallo en todos los tiers de hardware (NPU->GPU->CPU) para %s (slot=%d)", filepath.c_str(), slot_id);
        loader_->unload();
        return false;
    }
    return true;
}

bool KofuEngine::load_model_fd_slot(int slot_id, int fd, size_t size, const std::string& name) {
    cancel_generation();
    std::lock_guard<std::mutex> lock(engine_mutex_);

    if (fd < 0) {
        LOGE("Descriptor de archivo inválido: fd=%d", fd);
        return false;
    }

    if (!loader_->load_fd(fd, size, name)) {
        LOGE("Fallo en validación binaria de descriptor fd=%d", fd);
        close(fd);
        return false;
    }
    if (loader_->get_metadata().format != ModelFormat::GGUF) {
        LOGE("FD %d (%s) no es GGUF; rechazado por llama.cpp", fd, name.c_str());
        loader_->unload();
        close(fd);
        return false;
    }

    std::string proc_fd_path = "/proc/self/fd/" + std::to_string(fd);
    if (!load_model_slot_locked(slot_id, proc_fd_path, name, fd)) {
        LOGE("Fallo cargando FD %d en cascada NPU->GPU->CPU (slot=%d)", fd, slot_id);
        loader_->unload();
        return false;
    }
    return true;
}

bool KofuEngine::activate_slot(int slot_id) {
    cancel_generation();
    std::lock_guard<std::mutex> lock(engine_mutex_);
    return activate_slot_locked(slot_id, /*measure_swap=*/true);
}

void KofuEngine::unload_slot(int slot_id) {
    cancel_generation();
    std::lock_guard<std::mutex> lock(engine_mutex_);
    unload_slot_locked(slot_id);
    LOGI("Slot %d liberado correctamente", slot_id);
}

void KofuEngine::unload_all() {
    cancel_generation();
    std::lock_guard<std::mutex> lock(engine_mutex_);
    unload_all_locked();
    LOGI("Todos los slots y contexto llama.cpp liberados correctamente");
}

bool KofuEngine::is_slot_loaded(int slot_id) const {
    std::lock_guard<std::mutex> lock(engine_mutex_);
    auto it = slots_.find(slot_id);
    return it != slots_.end() && it->second.model != nullptr;
}

int KofuEngine::get_active_slot() const {
    std::lock_guard<std::mutex> lock(engine_mutex_);
    return active_slot_id_;
}

std::string KofuEngine::get_slot_model_name(int slot_id) const {
    std::lock_guard<std::mutex> lock(engine_mutex_);
    auto it = slots_.find(slot_id);
    return (it != slots_.end()) ? it->second.model_name : "";
}

bool KofuEngine::load_lora_adapter(int slot_id, const std::string& lora_path) {
    cancel_generation();
    std::lock_guard<std::mutex> lock(engine_mutex_);

    auto it = slots_.find(slot_id);
    if (it == slots_.end() || !it->second.model) {
        LOGE("load_lora_adapter(%d) falló: primero cargue el modelo base GGUF en el slot %d", slot_id, slot_id);
        return false;
    }

    ModelLoader lora_validator;
    if (!lora_validator.load(lora_path) || lora_validator.get_metadata().format != ModelFormat::GGUF) {
        LOGE("Archivo LoRA inválido o cabecera GGUF corrupta: %s", lora_path.c_str());
        return false;
    }

    ModelSlot& slot = it->second;
    if (slot.lora_adapter) {
        if (active_slot_id_ == slot_id && lctx_) {
            llama_set_adapters_lora(lctx_, nullptr, 0, nullptr);
            slot.applied_lora_scale = 0.0f;
        }
        llama_adapter_lora_free(slot.lora_adapter);
        slot.lora_adapter = nullptr;
    }

    llama_adapter_lora* adapter = llama_adapter_lora_init(slot.model, lora_path.c_str());
    if (!adapter) {
        LOGE("llama_adapter_lora_init falló para: %s", lora_path.c_str());
        return false;
    }

    slot.lora_adapter = adapter;
    slot.lora_path = lora_path;
    slot.lora_scale = 0.0f;
    slot.applied_lora_scale = -1.0f;

    LOGI("Adaptador LoRA cargado en slot %d: %s", slot_id, lora_path.c_str());
    return true;
}

bool KofuEngine::set_lora_scale(int slot_id, float scale) {
    cancel_generation();
    std::lock_guard<std::mutex> lock(engine_mutex_);

    auto it = slots_.find(slot_id);
    if (it == slots_.end() || !it->second.model) {
        LOGE("set_lora_scale(%d) falló: slot no cargado", slot_id);
        return false;
    }

    ModelSlot& slot = it->second;
    const float clamped = std::clamp(scale, 0.0f, 2.0f);
    if (clamped > 0.0f && !slot.lora_adapter) {
        LOGE("set_lora_scale(%d, %.2f) falló: no hay adaptador LoRA cargado en este slot", slot_id, clamped);
        return false;
    }

    auto t0 = std::chrono::steady_clock::now();
    slot.lora_scale = clamped;

    bool ok = true;
    if (active_slot_id_ == slot_id && lctx_) {
        ok = apply_lora_locked(slot);
    }

    auto t1 = std::chrono::steady_clock::now();
    const double swap_ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
    {
        std::lock_guard<std::mutex> s_lock(stats_mutex_);
        last_stats_.swap_ms = swap_ms;
        last_stats_.lora_scale = clamped;
    }
    LOGI("LoRA Hot-Swap en slot %d -> scale=%.2f en %.2f ms (ok=%d)", slot_id, clamped, swap_ms, ok ? 1 : 0);
    return ok;
}

void KofuEngine::unload_lora_adapter(int slot_id) {
    cancel_generation();
    std::lock_guard<std::mutex> lock(engine_mutex_);

    auto it = slots_.find(slot_id);
    if (it == slots_.end() || !it->second.lora_adapter) return;

    ModelSlot& slot = it->second;
    if (active_slot_id_ == slot_id && lctx_) {
        llama_set_adapters_lora(lctx_, nullptr, 0, nullptr);
        llama_memory_t mem = llama_get_memory(lctx_);
        if (mem) llama_memory_clear(mem, true);
        kv_cache_tokens_.clear();
        slot.applied_lora_scale = 0.0f;
    }
    llama_adapter_lora_free(slot.lora_adapter);
    slot.lora_adapter = nullptr;
    slot.lora_path.clear();
    slot.lora_scale = 0.0f;
    {
        std::lock_guard<std::mutex> s_lock(stats_mutex_);
        last_stats_.lora_scale = 0.0f;
    }
    LOGI("Adaptador LoRA liberado en slot %d", slot_id);
}

// ---- Backwards-compatible single-slot wrappers ----

bool KofuEngine::load_model(const std::string& filepath) {
    return load_model_slot(kSlotChat, filepath);
}

bool KofuEngine::load_model_fd(int fd, size_t size, const std::string& name) {
    return load_model_fd_slot(kSlotChat, fd, size, name);
}

void KofuEngine::unload_model() {
    unload_all();
}

bool KofuEngine::is_model_loaded() const {
    return is_model_loaded_.load();
}

std::string KofuEngine::get_model_name() const {
    std::lock_guard<std::mutex> lock(engine_mutex_);
    if (active_slot_id_ >= 0) {
        auto it = slots_.find(active_slot_id_);
        if (it != slots_.end()) return it->second.model_name;
    }
    if (!slots_.empty()) {
        return slots_.begin()->second.model_name;
    }
    return "";
}

int KofuEngine::get_backend_type() const {
    if (!is_model_loaded_.load()) return 0;
    return 2; // Motor local C++ (llama.cpp)
}

std::string KofuEngine::get_active_hardware_tier() const {
    return tier_to_cstr(active_tier_);
}

void KofuEngine::set_preferred_accelerator(int mode) {
    std::lock_guard<std::mutex> lock(engine_mutex_);
    switch (mode) {
        case 1: preferred_accelerator_ = PreferredAccelerator::FORCE_NPU; break;
        case 2: preferred_accelerator_ = PreferredAccelerator::FORCE_GPU; break;
        case 3: preferred_accelerator_ = PreferredAccelerator::FORCE_CPU; break;
        default: preferred_accelerator_ = PreferredAccelerator::AUTO_NPU_GPU_CPU; break;
    }
}

void KofuEngine::set_thermal_profile(int level) {
    const int clamped = std::clamp(level, 0, 3);
    const int prev = thermal_profile_.exchange(clamped);
    if (prev != clamped) {
        threadpools_dirty_.store(true);
        LOGI("ThermalProfile actualizado: %d -> %d", prev, clamped);
    }
    {
        std::lock_guard<std::mutex> s_lock(stats_mutex_);
        last_stats_.thermal_profile = clamped;
    }
    if (clamped == static_cast<int>(ThermalProfile::CRITICAL_COOLDOWN)) {
        std::unique_lock<std::mutex> lock(engine_mutex_, std::try_to_lock);
        if (lock.owns_lock() && !is_generating_.load()) {
            pause_threadpools_locked();
        }
    }
}

void KofuEngine::trim_memory(int level) {
    // Plan Sección 2 #1 & #5: TRIM_MEMORY_UI_HIDDEN (20) jamás debe cancelar inferencia ni borrar KV cache.
    if (level == kTrimUiHidden) {
        LOGI("MemoryGuard: ignorando TRIM_MEMORY_UI_HIDDEN (20) en motor nativo");
        return;
    }

    if (level == kTrimRunningModerate || level == kTrimRunningLow) {
        prefill_batch_cap_override_.store(level == kTrimRunningLow ? 64 : 128);
        LOGI("MemoryGuard: trim_memory(%d) -> reduciendo prefill batch cap (sin tocar KV ni inferencia)", level);
        return;
    }

    // Para RUNNING_CRITICAL (15) o niveles BACKGROUND/MODERATE/COMPLETE (>=40):
    // NUNCA abortar bruscamente una generación activa sin checkpoint; diferir recorte a frontera de turno/sección.
    if (is_generating_.load()) {
        pending_kv_trim_.store(true);
        prefill_batch_cap_override_.store(64);
        LOGW("MemoryGuard: trim_memory(%d) recibido durante inferencia activa -> recorte diferido a frontera de sección", level);
        return;
    }

    std::unique_lock<std::mutex> lock(engine_mutex_, std::try_to_lock);
    if (!lock.owns_lock()) {
        pending_kv_trim_.store(true);
        return;
    }

    // En reposo: limpiar KV cache y liberar slots inactivos si hay dual-resident
    if (lctx_) {
        llama_memory_t mem = llama_get_memory(lctx_);
        if (mem) {
            llama_memory_clear(mem, true);
        }
        kv_cache_tokens_.clear();
    }

    if (level == kTrimRunningCritical || level >= kTrimBackground) {
        std::vector<int> inactive_slots;
        for (const auto& [id, slot] : slots_) {
            (void)slot;
            if (id != active_slot_id_) {
                inactive_slots.push_back(id);
            }
        }
        for (int id : inactive_slots) {
            unload_slot_locked(id);
        }
    }

    if (level >= kTrimComplete) {
        // Presión extrema en reposo: liberar contexto activo (KV buffers) manteniendo pesos mmap o permitiendo reactivación
        destroy_active_context_locked();
    }

    pending_kv_trim_.store(false);
    LOGW("MemoryGuard: trim_memory(%d) ejecutado en reposo | RssAnon=%zu MB | AvailRAM=%zu MB",
         level, get_process_rss_anon_mb(), get_available_ram_mb());
}

void KofuEngine::clear_kv_cache() {
    std::unique_lock<std::mutex> lock(engine_mutex_, std::try_to_lock);
    if (!lock.owns_lock()) {
        pending_kv_trim_.store(true);
        return;
    }
    if (lctx_) {
        llama_memory_t mem = llama_get_memory(lctx_);
        if (mem) {
            llama_memory_clear(mem, true);
        }
    }
    kv_cache_tokens_.clear();
}

void KofuEngine::set_generation_config(const GenerationConfig& config) {
    std::lock_guard<std::mutex> lock(engine_mutex_);
    default_gen_config_.temperature = std::clamp(config.temperature, 0.0f, 2.0f);
    default_gen_config_.top_p = std::clamp(config.top_p, 0.05f, 1.0f);
    default_gen_config_.repeat_penalty = std::clamp(config.repeat_penalty, 1.0f, 2.0f);
    default_gen_config_.max_tokens = std::clamp(config.max_tokens, 8, 4096);
    if (!config.system_prompt.empty()) {
        default_gen_config_.system_prompt = config.system_prompt;
    }
    default_gen_config_.gbnf_grammar = config.gbnf_grammar;
    default_gen_config_.swa_full = config.swa_full;

    if (active_slot_id_ >= 0) {
        auto it = slots_.find(active_slot_id_);
        if (it != slots_.end() && !it->second.has_custom_config) {
            it->second.config = default_gen_config_;
        }
    }
}

void KofuEngine::set_slot_generation_config(int slot_id, const GenerationConfig& config) {
    std::lock_guard<std::mutex> lock(engine_mutex_);
    GenerationConfig sanitized;
    sanitized.temperature = std::clamp(config.temperature, 0.0f, 2.0f);
    sanitized.top_p = std::clamp(config.top_p, 0.05f, 1.0f);
    sanitized.repeat_penalty = std::clamp(config.repeat_penalty, 1.0f, 2.0f);
    sanitized.max_tokens = std::clamp(config.max_tokens, 8, 4096);
    sanitized.system_prompt = config.system_prompt.empty() ? default_gen_config_.system_prompt : config.system_prompt;
    sanitized.gbnf_grammar = config.gbnf_grammar;
    sanitized.swa_full = config.swa_full;

    auto it = slots_.find(slot_id);
    if (it != slots_.end()) {
        it->second.config = sanitized;
        it->second.has_custom_config = true;
    }
    if (slot_id == kSlotChat || slots_.empty()) {
        default_gen_config_ = sanitized;
    }
}

void KofuEngine::generate_stream(
    const std::string& prompt,
    const std::function<void(const std::string&)>& token_callback
) {
    std::vector<ChatTurn> history = {
        {"user", prompt}
    };
    generate_stream_history(history, token_callback);
}

void KofuEngine::generate_stream_history(
    const std::vector<ChatTurn>& history,
    const std::function<void(const std::string&)>& token_callback
) {
    std::lock_guard<std::mutex> lock(engine_mutex_);
    int target_slot = active_slot_id_;
    if (target_slot < 0 && !slots_.empty()) {
        target_slot = slots_.begin()->first;
    }
    if (target_slot < 0 || slots_.find(target_slot) == slots_.end()) {
        token_callback("Error [llama.cpp Backend]: Ningún modelo GGUF cargado en memoria.");
        return;
    }
    if (!activate_slot_locked(target_slot, /*measure_swap=*/false)) {
        token_callback("Error [llama.cpp Backend]: No se pudo activar el contexto del modelo.");
        return;
    }
    generate_stream_history_locked(slots_.at(target_slot), history, "", token_callback);
}

void KofuEngine::generate_stream_slot(
    int slot_id,
    const std::vector<ChatTurn>& history,
    const std::string& gbnf_grammar_override,
    const std::function<void(const std::string&)>& token_callback
) {
    std::lock_guard<std::mutex> lock(engine_mutex_);
    auto it = slots_.find(slot_id);
    if (it == slots_.end() || !it->second.model) {
        token_callback("Error [llama.cpp Backend]: El slot solicitado no tiene un modelo GGUF cargado.");
        return;
    }
    if (!activate_slot_locked(slot_id, /*measure_swap=*/true)) {
        token_callback("Error [llama.cpp Backend]: No se pudo activar el slot solicitado.");
        return;
    }
    generate_stream_history_locked(it->second, history, gbnf_grammar_override, token_callback);
}

void KofuEngine::generate_stream_history_locked(
    ModelSlot& slot,
    const std::vector<ChatTurn>& history,
    const std::string& gbnf_grammar_override,
    const std::function<void(const std::string&)>& token_callback
) {
    if (!slot.model || !lctx_) {
        token_callback("Error [llama.cpp Backend]: Ningún modelo GGUF cargado en memoria.");
        return;
    }

    is_cancelled_.store(false);
    is_generating_.store(true);

    // Reconstruir threadpools si el perfil térmico cambió desde el turno anterior
    if (threadpools_dirty_.load()) {
        rebuild_threadpools_locked();
    }

    // RAII guard: reanudar threadpools al entrar, pausar SIEMPRE al salir (0% CPU en reposo)
    struct ThreadpoolActiveGuard {
        KofuEngine* self;
        explicit ThreadpoolActiveGuard(KofuEngine* s) : self(s) {
            self->resume_threadpools_locked();
        }
        ~ThreadpoolActiveGuard() {
            self->pause_threadpools_locked();
            self->is_generating_.store(false);
        }
    } tp_guard(this);

    auto start_time = std::chrono::steady_clock::now();

    const GenerationConfig cfg = slot.has_custom_config ? slot.config : default_gen_config_;
    const std::string effective_grammar = !gbnf_grammar_override.empty()
        ? gbnf_grammar_override
        : cfg.gbnf_grammar;

    // 1. Determinar plantilla según el nombre del modelo
    PromptStyle prompt_style = PromptStyle::GEMMA;
    std::string lower_name = slot.model_name;
    std::transform(lower_name.begin(), lower_name.end(), lower_name.begin(), ::tolower);
    if (lower_name.find("270m") != std::string::npos || lower_name.find("muda-rag") != std::string::npos) {
        prompt_style = PromptStyle::MUDA_RAG_270M;
    } else if (lower_name.find("gemma4") != std::string::npos || lower_name.find("gemma-4") != std::string::npos) {
        prompt_style = PromptStyle::GEMMA_4;
    } else if (lower_name.find("chatml") != std::string::npos ||
               lower_name.find("qwen") != std::string::npos ||
               lower_name.find("smol") != std::string::npos) {
        prompt_style = PromptStyle::CHATML;
    } else if (lower_name.find("llama-3") != std::string::npos ||
               lower_name.find("llama3") != std::string::npos) {
        prompt_style = PromptStyle::LLAMA3;
    }

    // Resolver system prompt efectivo (respetando turno explícito "system" si existe)
    std::string effective_system = cfg.system_prompt;
    for (const auto& t : history) {
        std::string r = t.role;
        std::transform(r.begin(), r.end(), r.begin(), ::tolower);
        if (r == "system" && !t.content.empty()) {
            effective_system = t.content;
            break;
        }
    }

    std::string formatted_prompt = PromptFormatter::format_multi_turn_prompt(
        history,
        effective_system,
        prompt_style
    );

    const llama_vocab* vocab = llama_model_get_vocab(slot.model);
    if (!vocab) {
        token_callback("Error: No se pudo obtener el vocabulario del modelo.");
        return;
    }

    // 2. Tokenizar prompt formateado y calcular longitud EXACTA en tokens del system prompt (Audit #10)
    // LLAMA3 ya incluye <|begin_of_text|> en formatted_prompt -> evitar doble BOS.
    const bool add_special_bos = (prompt_style != PromptStyle::LLAMA3);
    std::vector<llama_token> tokens_list = tokenize_string(vocab, formatted_prompt, add_special_bos);
    if (tokens_list.empty()) {
        token_callback("Error al tokenizar la entrada.");
        return;
    }

    size_t system_prefix_tokens = 0;
    const std::string sys_prefix_str = PromptFormatter::format_system_prefix(effective_system, prompt_style);
    if (!sys_prefix_str.empty()) {
        std::vector<llama_token> sys_tokens = tokenize_string(vocab, sys_prefix_str, add_special_bos);
        system_prefix_tokens = sys_tokens.size();
    }

    const int32_t max_context = static_cast<int32_t>(llama_n_ctx(lctx_));
    const int32_t reserved_generation = std::min(512, max_context / 4);
    const int32_t max_prompt_budget = std::max(128, max_context - reserved_generation);

    // Calcular keep_prefix exacto (protegiendo el MUDA_SYSTEM_PROMPT completo sin superar el presupuesto)
    const size_t safe_keep_prefix = (system_prefix_tokens > 0)
        ? std::min<size_t>(system_prefix_tokens, static_cast<size_t>(max_prompt_budget) * 3 / 4)
        : std::min<size_t>(64, tokens_list.size() / 4);

    if (static_cast<int32_t>(tokens_list.size()) > max_prompt_budget) {
        LOGW("Prompt excede presupuesto de contexto (%zu > %d), aplicando poda segura preservando system_prefix=%zu...",
             tokens_list.size(), max_prompt_budget, safe_keep_prefix);
        const size_t excess = tokens_list.size() - static_cast<size_t>(max_prompt_budget);
        if (safe_keep_prefix + excess < tokens_list.size()) {
            tokens_list.erase(
                tokens_list.begin() + static_cast<std::ptrdiff_t>(safe_keep_prefix),
                tokens_list.begin() + static_cast<std::ptrdiff_t>(safe_keep_prefix + excess)
            );
        } else {
            tokens_list.erase(tokens_list.begin(), tokens_list.begin() + static_cast<std::ptrdiff_t>(excess));
        }
        kv_cache_tokens_.clear();
    }

    // 3. Reutilización incremental de KV Cache (Prefix Caching)
    size_t n_past = 0;
    while (n_past < kv_cache_tokens_.size() &&
           n_past + 1 < tokens_list.size() &&
           kv_cache_tokens_[n_past] == tokens_list[n_past]) {
        ++n_past;
    }

    llama_memory_t mem = llama_get_memory(lctx_);
    if (n_past == 0) {
        llama_memory_clear(mem, true);
        kv_cache_tokens_.clear();
    } else if (n_past < kv_cache_tokens_.size()) {
        if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(n_past), -1)) {
            llama_memory_clear(mem, true);
            kv_cache_tokens_.clear();
            n_past = 0;
        } else {
            kv_cache_tokens_.resize(n_past);
        }
    }

    const uint32_t kv_reused_count = static_cast<uint32_t>(n_past);

    LOGI("Inferencia | slot=%d | prompt=%zu | kv_reused=%u | sys_keep=%zu | grammar=%d | temp=%.2f | max_tok=%d | tier=%s",
         slot.slot_id, tokens_list.size(), kv_reused_count, safe_keep_prefix,
         effective_grammar.empty() ? 0 : 1, cfg.temperature, cfg.max_tokens, tier_to_cstr(active_tier_));

    // 4. Inicializar cadena de muestreo (Sampler Chain) + GBNF Grammar opcional
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler* smpl = llama_sampler_chain_init(sparams);

    // GBNF grammar primero en la cadena para restringir candidatos válidos antes de top_k/top_p
    if (!effective_grammar.empty()) {
        llama_sampler* grammar_smpl = llama_sampler_init_grammar(vocab, effective_grammar.c_str(), "root");
        if (grammar_smpl) {
            llama_sampler_chain_add(smpl, grammar_smpl);
        } else {
            LOGW("Gramática GBNF inválida; continuando sin restricción gramatical");
        }
    }

    // Mantener puntero no-propietario a penalties para sembrar solo penalties con tokens del prompt
    // (NUNCA alimentar tokens del prompt al sampler de gramática GBNF).
    llama_sampler* penalties_smpl = nullptr;
    if (cfg.repeat_penalty > 1.0f) {
        penalties_smpl = llama_sampler_init_penalties(
            llama_vocab_n_tokens(vocab), 64, cfg.repeat_penalty, 0.0f, 0.0f
        );
    }

    if (cfg.temperature <= 0.01f) {
        if (penalties_smpl) {
            llama_sampler_chain_add(smpl, penalties_smpl);
        }
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(cfg.top_p, 1));
        if (penalties_smpl) {
            llama_sampler_chain_add(smpl, penalties_smpl);
        }
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(cfg.temperature));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(static_cast<uint32_t>(std::time(nullptr))));
    }

    if (penalties_smpl) {
        const size_t penalty_seed_start = (tokens_list.size() > 64) ? (tokens_list.size() - 64) : 0;
        for (size_t i = penalty_seed_start; i < tokens_list.size(); ++i) {
            llama_sampler_accept(penalties_smpl, tokens_list[i]);
        }
    }

    // 5. Prefill adaptativo por perfil térmico y presión de memoria
    auto compute_prefill_batch = [&]() -> int32_t {
        int32_t cap = 256;
        switch (thermal_profile_.load()) {
            case static_cast<int>(ThermalProfile::WARM_SUSTAINED): cap = 192; break;
            case static_cast<int>(ThermalProfile::HOT_PACING):     cap = 128; break;
            case static_cast<int>(ThermalProfile::CRITICAL_COOLDOWN): cap = 64; break;
            default: cap = 256; break;
        }
        const int mem_cap = prefill_batch_cap_override_.load();
        if (mem_cap > 0 && mem_cap < cap) cap = mem_cap;
        const int32_t ctx_batch = static_cast<int32_t>(llama_n_batch(lctx_));
        if (ctx_batch > 0 && ctx_batch < cap) cap = ctx_batch;
        return std::max<int32_t>(32, cap);
    };

    const int32_t prefill_batch_size = compute_prefill_batch();
    llama_batch batch = llama_batch_init(prefill_batch_size, 0, 1);
    bool prompt_interrupted = false;

    auto prefill_start = std::chrono::steady_clock::now();
    size_t prefill_tokens_evaluated = 0;

    for (size_t i = n_past; i < tokens_list.size(); i += static_cast<size_t>(prefill_batch_size)) {
        if (is_cancelled_.load()) {
            prompt_interrupted = true;
            break;
        }

        const int32_t n_eval = static_cast<int32_t>(
            std::min(static_cast<size_t>(prefill_batch_size), tokens_list.size() - i)
        );
        for (int32_t j = 0; j < n_eval; ++j) {
            batch.token[j] = tokens_list[i + static_cast<size_t>(j)];
            batch.pos[j] = static_cast<llama_pos>(i + static_cast<size_t>(j));
            batch.n_seq_id[j] = 1;
            batch.seq_id[j][0] = 0;
            batch.logits[j] = (i + static_cast<size_t>(j) == tokens_list.size() - 1);
        }
        batch.n_tokens = n_eval;

        if (llama_decode(lctx_, batch) != 0) {
            LOGE("llama_decode falló al procesar tokens del prompt");
            llama_memory_clear(mem, true);
            kv_cache_tokens_.clear();
            token_callback("\n[Error de decodificación en prompt]");
            llama_batch_free(batch);
            llama_sampler_free(smpl);
            return;
        }

        prefill_tokens_evaluated += static_cast<size_t>(n_eval);
        kv_cache_tokens_.insert(
            kv_cache_tokens_.end(),
            tokens_list.begin() + static_cast<std::ptrdiff_t>(i),
            tokens_list.begin() + static_cast<std::ptrdiff_t>(i + static_cast<size_t>(n_eval))
        );
    }

    auto prefill_end = std::chrono::steady_clock::now();
    const double prefill_sec = std::chrono::duration<double>(prefill_end - prefill_start).count();
    const double prefill_tps = (prefill_sec > 1e-6 && prefill_tokens_evaluated > 0)
        ? (static_cast<double>(prefill_tokens_evaluated) / prefill_sec)
        : 0.0;

    if (prompt_interrupted || is_cancelled_.load()) {
        token_callback("\n[Generación cancelada]");
        llama_batch_free(batch);
        llama_sampler_free(smpl);
        return;
    }

    // 6. Bucle de generación autoregresiva con Context Shifting exacto, LMK Guard actualizado y métricas separadas
    llama_pos n_cur = static_cast<llama_pos>(tokens_list.size());
    const uint32_t max_generated_tokens = static_cast<uint32_t>(
        std::clamp(cfg.max_tokens, 8, max_context)
    );
    uint32_t token_count = 0;
    bool low_ram_triggered = false;

    double ttft_ms = 0.0;
    double decode_tps_ema = 0.0;
    constexpr double kEmaAlpha = 2.0 / (32.0 + 1.0); // EMA 32 tokens
    auto prev_tok_time = prefill_end;
    bool has_first_token = false;

    std::string utf8_accumulator;
    auto emit_utf8_safe = [&](const std::string& piece, bool flush = false) {
        utf8_accumulator += piece;
        if (flush) {
            if (!utf8_accumulator.empty()) {
                token_callback(utf8_accumulator);
                utf8_accumulator.clear();
            }
            return;
        }
        size_t incomplete = count_incomplete_utf8_trailing_bytes(utf8_accumulator);
        if (incomplete < utf8_accumulator.length()) {
            size_t valid_len = utf8_accumulator.length() - incomplete;
            token_callback(utf8_accumulator.substr(0, valid_len));
            utf8_accumulator.erase(0, valid_len);
        }
    };

    const size_t min_safe_ram = (std::string(KOFU_SILICON_TIER_STR) == "7NM") ? 300 : 450;
    char piece_buf[256];

    while (token_count < max_generated_tokens) {
        if (is_cancelled_.load()) {
            emit_utf8_safe("", true);
            token_callback("\n[Generación cancelada]");
            break;
        }

        // LMK Circuit Breaker cada 16 tokens: 450 MB (5nm/Frontier) / 300 MB (7nm)
        if (token_count > 0 && (token_count % 16 == 0)) {
            const size_t avail_mb = get_available_ram_mb();
            if (avail_mb < min_safe_ram) {
                LOGW("LMK Guard activado (RAM libre=%zu MB < %zu MB, RssAnon=%zu MB), deteniendo generación segura",
                     avail_mb, min_safe_ram, get_process_rss_anon_mb());
                low_ram_triggered = true;
                emit_utf8_safe("", true);
                break;
            }
        }

        // Context Shifting automático con keep_prefix EXACTO del system prompt (Audit #10)
        if (n_cur >= max_context - 4) {
            if (mem && llama_memory_can_shift(mem)) {
                const llama_pos n_keep = static_cast<llama_pos>(
                    std::min<size_t>(safe_keep_prefix, static_cast<size_t>(std::max<llama_pos>(16, n_cur - 64)))
                );
                const llama_pos n_discard = std::max<llama_pos>(64, (n_cur - n_keep) / 2);
                if (n_discard > 0 && n_keep + n_discard < n_cur) {
                    llama_memory_seq_rm(mem, 0, n_keep, n_keep + n_discard);
                    llama_memory_seq_add(mem, 0, n_keep + n_discard, n_cur, -n_discard);
                    if (static_cast<size_t>(n_keep + n_discard) <= kv_cache_tokens_.size()) {
                        kv_cache_tokens_.erase(
                            kv_cache_tokens_.begin() + n_keep,
                            kv_cache_tokens_.begin() + n_keep + n_discard
                        );
                    }
                    n_cur -= n_discard;
                    LOGI("Context Shifting ejecutado: keep=%d, descartados=%d, n_cur=%d/%d",
                         static_cast<int>(n_keep), static_cast<int>(n_discard),
                         static_cast<int>(n_cur), max_context);
                } else {
                    break;
                }
            } else {
                LOGW("Límite de contexto alcanzado (%d) y arquitectura/swa_full=false sin shifting; finalizando turno.", max_context);
                break;
            }
        }

        llama_token new_token_id = llama_sampler_sample(smpl, lctx_, -1);
        llama_sampler_accept(smpl, new_token_id);

        auto now_tok = std::chrono::steady_clock::now();
        if (!has_first_token) {
            ttft_ms = std::chrono::duration<double, std::milli>(now_tok - start_time).count();
            has_first_token = true;
            prev_tok_time = now_tok;
        } else {
            const double dt_sec = std::chrono::duration<double>(now_tok - prev_tok_time).count();
            if (dt_sec > 1e-6) {
                const double inst_tps = 1.0 / dt_sec;
                decode_tps_ema = (decode_tps_ema <= 0.0)
                    ? inst_tps
                    : (kEmaAlpha * inst_tps + (1.0 - kEmaAlpha) * decode_tps_ema);
            }
            prev_tok_time = now_tok;
        }

        if (llama_vocab_is_eog(vocab, new_token_id)) {
            break;
        }

        int32_t n_piece = llama_token_to_piece(vocab, new_token_id, piece_buf, sizeof(piece_buf), 0, false);
        if (n_piece < 0) {
            std::vector<char> dynamic_buf(static_cast<size_t>(-n_piece));
            n_piece = llama_token_to_piece(vocab, new_token_id, dynamic_buf.data(), static_cast<int32_t>(dynamic_buf.size()), 0, false);
            if (n_piece > 0) {
                std::string piece_str(dynamic_buf.data(), static_cast<size_t>(n_piece));
                emit_utf8_safe(piece_str, false);
                token_count++;
            }
        } else if (n_piece > 0) {
            std::string piece_str(piece_buf, static_cast<size_t>(n_piece));
            emit_utf8_safe(piece_str, false);
            token_count++;
        }

        // Pacing térmico adaptativo en HOT_PACING (2 ms/tok) y CRITICAL_COOLDOWN (10 ms/tok)
        const int cur_thermal = thermal_profile_.load();
        if (cur_thermal == static_cast<int>(ThermalProfile::HOT_PACING)) {
            std::this_thread::sleep_for(std::chrono::milliseconds(2));
        } else if (cur_thermal >= static_cast<int>(ThermalProfile::CRITICAL_COOLDOWN)) {
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
        }

        batch.n_tokens = 1;
        batch.token[0] = new_token_id;
        batch.pos[0] = n_cur;
        batch.n_seq_id[0] = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0] = 1;

        n_cur++;

        if (llama_decode(lctx_, batch) != 0) {
            LOGE("llama_decode falló durante la generación");
            llama_memory_clear(mem, true);
            kv_cache_tokens_.clear();
            break;
        }

        kv_cache_tokens_.push_back(new_token_id);
    }

    emit_utf8_safe("", true);

    llama_batch_free(batch);
    llama_sampler_free(smpl);

    // Recorte diferido en frontera de turno/sección (sin abortar generación a medias)
    if ((low_ram_triggered || pending_kv_trim_.exchange(false)) && mem) {
        llama_memory_clear(mem, true);
        kv_cache_tokens_.clear();
        LOGI("MemoryGuard: KV cache recortado limpiamente al finalizar turno/sección");
    }

    auto end_time = std::chrono::steady_clock::now();
    const double elapsed = std::chrono::duration<double>(end_time - start_time).count();
    const double decode_total_sec = std::chrono::duration<double>(end_time - prefill_end).count();
    if (decode_tps_ema <= 0.0 && token_count > 0 && decode_total_sec > 1e-6) {
        decode_tps_ema = static_cast<double>(token_count) / decode_total_sec;
    }

    const size_t rss_mb = get_process_rss_mb();
    const size_t rss_anon_mb = get_process_rss_anon_mb();
    const size_t rss_file_mb = get_process_rss_file_mb();
    const size_t avail_mb = get_available_ram_mb();

    {
        std::lock_guard<std::mutex> s_lock(stats_mutex_);
        last_stats_.tokens_generated = token_count;
        last_stats_.elapsed_seconds = elapsed;
        last_stats_.tokens_per_second = (elapsed > 0.0) ? (static_cast<double>(token_count) / elapsed) : 0.0;
        last_stats_.ttft_ms = ttft_ms;
        last_stats_.prefill_tps = prefill_tps;
        last_stats_.decode_tps = decode_tps_ema;
        last_stats_.kv_reused_tokens = kv_reused_count;
        last_stats_.memory_rss_mb = rss_mb;
        last_stats_.rss_anon_mb = rss_anon_mb;
        last_stats_.rss_file_mb = rss_file_mb;
        last_stats_.available_ram_mb = avail_mb;
        last_stats_.active_slot = slot.slot_id;
        last_stats_.lora_scale = (slot.lora_adapter && slot.lora_scale > 0.0f) ? slot.lora_scale : 0.0f;
        last_stats_.thermal_profile = thermal_profile_.load();
        last_stats_.swa_full = active_ctx_swa_full_;
        last_stats_.hardware_tier = tier_to_cstr(active_tier_);
        last_stats_.soc_model = soc_model_;
        last_stats_.backend_name = std::string("llama.cpp ") + tier_to_cstr(active_tier_);
    }

    LOGI("Inferencia completada | slot=%d | tok=%u | ttft=%.1fms | prefill=%.1f t/s | decode=%.1f t/s | kv_reused=%u | RssAnon=%zuMB RssFile=%zuMB Avail=%zuMB",
         slot.slot_id, token_count, ttft_ms, prefill_tps, decode_tps_ema, kv_reused_count,
         rss_anon_mb, rss_file_mb, avail_mb);
}

void KofuEngine::cancel_generation() {
    is_cancelled_.store(true);
}

std::string KofuEngine::get_stats_json() const {
    std::lock_guard<std::mutex> lock(stats_mutex_);
    const size_t live_avail = get_available_ram_mb();
    const size_t live_anon = get_process_rss_anon_mb();
    const size_t live_file = get_process_rss_file_mb();
    const size_t live_rss = get_process_rss_mb();

    std::ostringstream ss;
    ss << "{"
       << "\"tokens_generated\":" << last_stats_.tokens_generated << ","
       << "\"elapsed_seconds\":" << last_stats_.elapsed_seconds << ","
       << "\"tokens_per_sec\":" << last_stats_.tokens_per_second << ","
       << "\"swap_ms\":" << last_stats_.swap_ms << ","
       << "\"ttft_ms\":" << last_stats_.ttft_ms << ","
       << "\"prefill_tps\":" << last_stats_.prefill_tps << ","
       << "\"decode_tps\":" << last_stats_.decode_tps << ","
       << "\"kv_reused_tokens\":" << last_stats_.kv_reused_tokens << ","
       << "\"memory_rss_mb\":" << (live_rss > 0 ? live_rss : last_stats_.memory_rss_mb) << ","
       << "\"rss_anon_mb\":" << (live_anon > 0 ? live_anon : last_stats_.rss_anon_mb) << ","
       << "\"rss_file_mb\":" << (live_file > 0 ? live_file : last_stats_.rss_file_mb) << ","
       << "\"available_ram_mb\":" << (live_avail > 0 ? live_avail : last_stats_.available_ram_mb) << ","
       << "\"n_ctx\":" << last_stats_.active_n_ctx << ","
       << "\"active_slot\":" << last_stats_.active_slot << ","
       << "\"lora_scale\":" << last_stats_.lora_scale << ","
       << "\"thermal_profile\":" << thermal_profile_.load() << ","
       << "\"swa_full\":" << (last_stats_.swa_full ? "true" : "false") << ","
       << "\"hardware_tier\":\"" << json_escape(last_stats_.hardware_tier) << "\","
       << "\"silicon_tier\":\"" << json_escape(KOFU_SILICON_TIER_STR) << "\","
       << "\"isa_arch\":\"" << json_escape(KOFU_ARM_ARCH_STR) << "\","
       << "\"soc_model\":\"" << json_escape(last_stats_.soc_model) << "\","
       << "\"backend\":\"" << json_escape(last_stats_.backend_name) << "\""
       << "}";
    return ss.str();
}

} // namespace kofu
