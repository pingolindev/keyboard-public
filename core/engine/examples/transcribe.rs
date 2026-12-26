// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: Apache-2.0 OR MIT

//! Times a voice model on WAV files (16-bit PCM, mono, 16 kHz):
//! `cargo run --release --features voice --example transcribe -- <model> <threads> <fit|full> <wav>...`
//! `fit` lets a Whisper model hear only the sound there is, `full` half a minute.
//! `VOICE_LANGUAGE=de` names the language for a Whisper model of many
//! languages; without it the model detects it.

use pingolin_keyboard_engine::voice::{VoiceModel, read_wav};
use std::sync::atomic::AtomicBool;
use std::time::Instant;

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let [model, threads, window, wavs @ ..] = args.as_slice() else {
        eprintln!("usage: transcribe <model> <threads> <fit|full> <audio.wav>...");
        std::process::exit(2);
    };
    let threads = threads.parse().expect("a number of threads");
    let language = std::env::var("VOICE_LANGUAGE").ok();
    let began = Instant::now();
    let voice = VoiceModel::open(model.clone()).expect("open model");
    println!("loaded in {:.2} s", began.elapsed().as_secs_f64());
    for wav in wavs {
        let sound = std::fs::read(wav).expect("read wav");
        let samples = read_wav(&sound).expect("16-bit mono 16 kHz WAV");
        let began = Instant::now();
        let stop = AtomicBool::new(false);
        let text = voice
            .write_down(&samples, language.clone(), threads, window == "fit", &stop)
            .expect("transcribe");
        println!(
            "{wav}: {:.1} s of sound in {:.2} s: {text}",
            samples.len() as f64 / 16_000.0,
            began.elapsed().as_secs_f64()
        );
    }
}
