// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: Apache-2.0 OR MIT

//! Plays WAV files as live dictations, for tuning `dictation.rs`:
//! `cargo run --release --features voice --example dictate -- <model> <threads> <base,rate> <wav>...`
//! The clock is made up: a try takes `base` seconds and `rate` more for each
//! second of sound, as measured on a phone, whatever it takes here. Prints a
//! line of JSON for each file: what showed when, and the text at the end.
//! `VOICE_LANGUAGE=de` names the language for a Whisper model of many
//! languages; without it the model detects it.

use pingolin_keyboard_engine::dictation::{Ear, Listening, RATE, Step, Why, plausible};
use pingolin_keyboard_engine::voice::{VoiceError, VoiceModel, read_wav};
use std::sync::Arc;
use std::sync::atomic::AtomicBool;

struct Model {
    voice: Arc<VoiceModel>,
    language: Option<String>,
    threads: u32,
}

impl Ear for Model {
    fn hear(&mut self, sound: &[f32], why: Why) -> Result<Option<String>, VoiceError> {
        let stop = AtomicBool::new(false);
        let write = |fit| {
            self.voice
                .write_down(sound, self.language.clone(), self.threads, fit, &stop)
        };
        let text = write(true)?;
        if plausible(&text, sound.len() as f32 / RATE as f32) {
            Ok(Some(text))
        } else if why == Why::Preview {
            Ok(None)
        } else {
            write(false).map(Some)
        }
    }
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let [model, threads, cost, wavs @ ..] = args.as_slice() else {
        eprintln!("usage: dictate <model> <threads> <base,rate> <audio.wav>...");
        std::process::exit(2);
    };
    let (base, rate) = cost.split_once(',').expect("base,rate");
    let (base, rate): (f32, f32) = (base.parse().unwrap(), rate.parse().unwrap());
    let mut ear = Model {
        voice: VoiceModel::open(model.clone()).expect("open model"),
        language: std::env::var("VOICE_LANGUAGE").ok(),
        threads: threads.parse().expect("a number of threads"),
    };
    for wav in wavs {
        let bytes = std::fs::read(wav).expect("read wav");
        let sound: Vec<i16> = read_wav(&bytes)
            .expect("16-bit mono 16 kHz WAV")
            .iter()
            .map(|s| (s * 32768.0) as i16)
            .collect();
        let chunk = RATE / 10;
        let mut listening = Listening::new(true);
        let (mut at, mut settled, mut shown) = (0, String::new(), Vec::new());
        let (mut tries, mut busy) = (0, 0.0);
        let mut record = |listening: &mut Listening| {
            let from = at.min(sound.len());
            let mut next = sound[from..(at + chunk).min(sound.len())].to_vec();
            next.resize(chunk, 0);
            at += chunk;
            if !listening.paused() {
                listening.add(&next);
            } else {
                listening.end();
            }
            at
        };
        let mut now = 0;
        loop {
            match listening.next() {
                Step::Done => break,
                Step::Wait => now = record(&mut listening),
                Step::Hear { from, to, why } => {
                    let text = ear.hear(&listening.stretch(from, to), why).expect("hear");
                    let seconds = base + rate * (to - from) as f32 / RATE as f32;
                    tries += 1;
                    busy += seconds;
                    for _ in 0..(seconds * 10.0).round() as usize {
                        now = record(&mut listening);
                    }
                    let part = listening.heard(from, to, why, text.as_deref(), seconds);
                    for piece in [&part.settled] {
                        if !piece.is_empty() {
                            settled = format!("{settled} {piece}").trim().to_owned();
                        }
                    }
                    let text = format!("{settled} {}", part.open).trim().to_owned();
                    shown.push((now * 1000 / RATE, text));
                    if part.last {
                        break;
                    }
                }
            }
        }
        let rest = listening.rest().settled;
        let text = format!("{settled} {rest}").trim().to_owned();
        let name = std::path::Path::new(wav)
            .file_stem()
            .unwrap()
            .to_string_lossy();
        let seconds = sound.len() as f32 / RATE as f32;
        println!(
            "{}",
            serde_json::json!({"name": name, "seconds": seconds, "shown": shown, "text": text, "tries": tries, "busy": busy})
        );
    }
}
