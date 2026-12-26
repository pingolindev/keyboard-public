// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: Apache-2.0 OR MIT

// A narrow C interface to whisper.cpp for the engine's voice module: open a
// model file, turn 16 kHz mono samples into text, close. It takes both kinds
// of model whisper.cpp runs, Whisper and Parakeet. The parameters are set
// here, where the headers define their structs, so Rust needs no copy of them.
// Nothing is logged: the logs go to a function that drops them.

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#include "parakeet.h"
#include "whisper.h"

namespace {
void drop_log(enum ggml_log_level, const char *, void *) {}

constexpr float NO_SPEECH = 0.6f;

// Whisper reads sound in steps of 320 samples, 1500 at most (30 seconds).
constexpr int STEP_SAMPLES = 320;
constexpr int MAX_STEPS = 1500;
// Silence a model needs after the sound when it hears less than 30 seconds.
constexpr int EXTRA_STEPS = 64;

// Whisper models know over 50,000 word pieces, Parakeet models 8,192.
constexpr int32_t WHISPER_VOCABULARY = 50000;

char *copy(const std::string &text) {
    char *out = static_cast<char *>(std::malloc(text.size() + 1));
    if (out != nullptr) std::memcpy(out, text.c_str(), text.size() + 1);
    return out;
}
}

extern "C" {

struct pk_voice {
    whisper_context *whisper;    // one of the two
    parakeet_context *parakeet;
};

pk_voice *pk_voice_open(const char *path) {
    whisper_log_set(drop_log, nullptr);
    parakeet_log_set(drop_log, nullptr);

    // Both kinds of file start with the same mark, then the vocabulary's size.
    int32_t head[2] = {0, 0};
    FILE *file = std::fopen(path, "rb");
    if (file == nullptr) return nullptr;
    const size_t got = std::fread(head, sizeof(int32_t), 2, file);
    std::fclose(file);
    if (got != 2) return nullptr;

    pk_voice opened = {nullptr, nullptr};
    if (head[1] > 0 && head[1] < WHISPER_VOCABULARY) {
        parakeet_context_params params = parakeet_context_default_params();
        params.use_gpu = false;
        opened.parakeet = parakeet_init_from_file_with_params(path, params);
    } else {
        whisper_context_params params = whisper_context_default_params();
        params.use_gpu = false;
        opened.whisper = whisper_init_from_file_with_params(path, params);
    }
    if (opened.whisper == nullptr && opened.parakeet == nullptr) return nullptr;

    auto *voice = static_cast<pk_voice *>(std::malloc(sizeof(pk_voice)));
    if (voice == nullptr) {
        whisper_free(opened.whisper);
        parakeet_free(opened.parakeet);
        return nullptr;
    }
    *voice = opened;
    return voice;
}

int pk_voice_is_multilingual(const pk_voice *voice) {
    if (voice == nullptr) return 0;
    return voice->whisper == nullptr || whisper_is_multilingual(voice->whisper) ? 1 : 0;
}

// The text for `n` samples, or null on failure. `language` is a whisper
// language code ("en", "de"), or null to detect it; Parakeet always detects
// it. `fit`: a Whisper model hears only the samples and a second of silence,
// not 30 seconds; for models trained for it. `stop` is called now and then with
// `asked`: true ends the work. Free with pk_voice_free_text.
char *pk_voice_transcribe(pk_voice *voice, const float *samples, int n, const char *language, int threads, int fit,
                          bool (*stop)(void *), void *asked) {
    if (voice == nullptr || samples == nullptr || n <= 0) return nullptr;
    if (threads < 1) threads = 1;
    std::string text;

    if (voice->parakeet != nullptr) {
        parakeet_full_params params = parakeet_full_default_params(PARAKEET_SAMPLING_GREEDY);
        params.n_threads = threads;
        params.no_context = true;
        params.abort_callback = stop;
        params.abort_callback_user_data = asked;
        if (parakeet_full(voice->parakeet, params, samples, n) != 0) return nullptr;
        const int segments = parakeet_full_n_segments(voice->parakeet);
        for (int i = 0; i < segments; i++) {
            const char *segment = parakeet_full_get_segment_text(voice->parakeet, i);
            if (segment != nullptr) text += segment;
        }
        return copy(text);
    }

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = threads;
    params.translate = false;
    params.no_context = true;
    params.no_timestamps = true;
    params.single_segment = false;
    params.print_special = false;
    params.print_progress = false;
    params.print_realtime = false;
    params.print_timestamps = false;
    params.suppress_blank = true;
    params.suppress_nst = true;
    params.language = language == nullptr ? "auto" : language;
    params.detect_language = false;
    params.abort_callback = stop;
    params.abort_callback_user_data = asked;
    const int steps = (n + STEP_SAMPLES - 1) / STEP_SAMPLES + EXTRA_STEPS;
    if (fit != 0 && steps < MAX_STEPS) {
        params.audio_ctx = steps;
        params.single_segment = true;
        // One try, and no more words than can be said in the time: a model that
        // loses the thread would go on for long.
        params.temperature_inc = 0.0f;
        params.max_tokens = 24 + steps / 5;
    }
    if (whisper_full(voice->whisper, params, samples, n) != 0) return nullptr;
    const int segments = whisper_full_n_segments(voice->whisper);
    for (int i = 0; i < segments; i++) {
        // Whisper invents words for silence and noise ("you", "Thank you."):
        // a segment it rates as probably not speech is left out.
        if (whisper_full_get_segment_no_speech_prob(voice->whisper, i) > NO_SPEECH) continue;
        const char *segment = whisper_full_get_segment_text(voice->whisper, i);
        if (segment != nullptr) text += segment;
    }
    return copy(text);
}

void pk_voice_free_text(char *text) { std::free(text); }

void pk_voice_close(pk_voice *voice) {
    if (voice == nullptr) return;
    whisper_free(voice->whisper);
    parakeet_free(voice->parakeet);
    std::free(voice);
}

}  // extern "C"
