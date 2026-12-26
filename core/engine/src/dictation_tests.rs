// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: Apache-2.0 OR MIT

//! Whole dictations with a made-up speaker and a made-up model, on a clock
//! that only the test moves.

use super::*;

/// A word as said: its place in the sound, and as written in its sentence.
#[derive(Debug, Clone)]
struct Said {
    word: String,
    from: usize,
    to: usize,
}

/// What is said, and how loud speech and the room are.
struct Speaker {
    said: Vec<Said>,
    voice: i32,
    room: i32,
}

impl Speaker {
    /// `script`: words, and numbers for pauses in milliseconds. A word takes
    /// 300 ms; words follow each other after 40 ms.
    fn new(script: &str) -> Self {
        let (mut said, mut at) = (Vec::new(), ms(600));
        for token in script.split_whitespace() {
            if let Ok(pause) = token.parse::<usize>() {
                at += ms(pause);
                continue;
            }
            let (from, to) = (at, at + ms(300));
            let word = token.to_owned();
            said.push(Said { word, from, to });
            at = to + ms(40);
        }
        Speaker {
            said,
            voice: 2000,
            room: 30,
        }
    }

    fn end(&self) -> usize {
        self.said.last().map_or(0, |w| w.to)
    }

    fn sound(&self, from: usize, count: usize) -> Vec<i16> {
        let near = |w: &&Said| w.from < from + count && w.to > from;
        let words: Vec<&Said> = self.said.iter().filter(near).collect();
        (from..from + count)
            .map(|at| {
                let word = words.iter().find(|w| (w.from..w.to).contains(&at));
                let size = match word {
                    // Words start softly and are not all as loud as each other.
                    Some(w) if at < w.from + ms(60) => self.room.max(self.voice / 8),
                    Some(w) => self.voice * (6 + w.from as i32 / 640 % 5) / 10,
                    None => self.room,
                };
                // A tone with some roughness, so that every frame has its loudness.
                let wave = [0, 7, 10, 7, 0, -7, -10, -7][at % 8] * size / 10;
                (wave + (at as i32 * 31 % 7 - 3) * size / 40) as i16
            })
            .collect()
    }

    /// The sound as a phone records it.
    fn bytes(&self, from: usize, count: usize) -> Vec<u8> {
        let sound = self.sound(from, count);
        sound.iter().flat_map(|s| s.to_le_bytes()).collect()
    }

    fn text(&self) -> String {
        let words: Vec<&str> = self.said.iter().map(|w| w.word.as_str()).collect();
        words.join(" ")
    }

    /// What a model writes for a stretch: the words in it as a text of its
    /// own, with a capital and a period. A word cut at the end comes out wrong.
    fn written(&self, from: usize, to: usize) -> String {
        let mut words: Vec<String> = Vec::new();
        for w in &self.said {
            if w.from >= from && w.to <= to {
                words.push(w.word.clone());
            } else if w.from >= from && w.from + ms(100) < to {
                words.push(format!("{}x", key(&w.word)));
            }
        }
        if let Some(first) = words.first_mut() {
            let mut chars = first.chars();
            let start = chars.next().unwrap();
            *first = start.to_uppercase().chain(chars).collect();
        }
        if let Some(last) = words.last_mut() {
            let bare = last.trim_end_matches([',', '.']).to_owned();
            *last = bare + ".";
        }
        words.join(" ")
    }
}

/// How a dictation went: what was on the screen after each part, and when.
struct Played {
    shown: Vec<(usize, String)>,
    settled: String,
    tries: usize,
    /// The most sound kept at once.
    kept: usize,
}

fn join(a: &str, b: &str) -> String {
    format!("{a} {b}").trim().to_owned()
}

/// Plays `speaker` to the logic, with a model that takes `pace` seconds for a
/// second of sound. The user taps Stop at `stop`, or stays silent at the end.
fn play(speaker: &Speaker, live: bool, pace: f32, stop: Option<usize>) -> Played {
    let mut hear = |from: usize, to: usize, _: Why| Some(speaker.written(from, to));
    play_with(speaker, live, pace, stop, &mut hear)
}

fn play_with(
    speaker: &Speaker,
    live: bool,
    pace: f32,
    stop: Option<usize>,
    hear: &mut dyn FnMut(usize, usize, Why) -> Option<String>,
) -> Played {
    let mut listening = Listening::new(live);
    let (mut now, chunk) = (0, ms(100));
    let mut over = false;
    let mut record = |listening: &mut Listening, over: &mut bool| {
        if *over {
            return;
        }
        listening.add(&speaker.sound(now, chunk));
        now += chunk;
        if listening.paused() || stop.is_some_and(|s| now >= s) {
            listening.end();
            *over = true;
        }
    };
    let mut played = Played {
        shown: Vec::new(),
        settled: String::new(),
        tries: 0,
        kept: 0,
    };
    for _ in 0..100_000 {
        played.kept = played.kept.max(listening.sound.len());
        match listening.next() {
            Step::Done => {
                let rest = listening.rest();
                assert!(listening.sound.is_empty());
                played.settled = join(&played.settled, &rest.settled);
                return played;
            }
            Step::Wait => {
                assert!(!over, "waits for sound that never comes");
                record(&mut listening, &mut over);
            }
            Step::Hear { from, to, why } => {
                assert!(from < to && to <= listening.len());
                assert!(
                    to - from <= LONGEST + ms(200) || !live,
                    "too long for a model"
                );
                played.tries += 1;
                let sound = listening.stretch(from, to);
                assert_eq!(sound.len(), to - from);
                let text = hear(from, to, why);
                let seconds = pace * (to - from) as f32 / RATE as f32;
                for _ in 0..(seconds * 10.0).round() as usize {
                    record(&mut listening, &mut over);
                }
                let part = listening.heard(from, to, why, text.as_deref(), seconds);
                played.settled = join(&played.settled, &part.settled);
                let screen = join(&played.settled, &part.open);
                played.shown.push((listening.len(), screen));
                if part.last {
                    assert_eq!(part.open, "");
                    assert!(listening.sound.is_empty());
                    return played;
                }
            }
        }
    }
    panic!("the dictation never ends");
}

fn keys(text: &str) -> Vec<String> {
    text.split_whitespace().map(key).collect()
}

const SPEECH: &str = "I am very tired of being all alone here, 350 and it is late.";

#[test]
fn words_show_while_the_user_speaks() {
    let speaker = Speaker::new(SPEECH);
    let played = play(&speaker, true, 0.1, None);
    assert_eq!(played.settled, speaker.text());
    let during = played.shown.iter().filter(|(at, _)| *at < speaker.end());
    assert!(during.count() >= 8);
    // Every word is on the screen soon after it was said.
    for (i, w) in speaker.said.iter().enumerate() {
        let shown = played.shown.iter().find(|(_, text)| {
            let k = keys(text);
            k.len() > i && k[i] == key(&w.word)
        });
        let (at, _) = shown.expect("shown");
        assert!(
            *at <= w.to + ms(1400),
            "{} after {} ms",
            w.word,
            (at - w.to) / ms(1)
        );
    }
}

#[test]
fn the_last_screen_has_every_word() {
    let speaker = Speaker::new(SPEECH);
    let played = play(&speaker, true, 0.1, None);
    let (_, last) = played.shown.last().unwrap();
    assert_eq!(keys(last), keys(&speaker.text()));
}

#[test]
fn words_on_the_screen_change_little() {
    // The model hears a word wrong now and then, and never knows the last one.
    let speaker = Speaker::new(SPEECH);
    let mut tries = 0;
    let mut hear = |from: usize, to: usize, _: Why| {
        tries += 1;
        let text = speaker.written(from, to);
        let wrong = to < speaker.end() && tries % 4 == 0;
        Some(if wrong {
            text.replace("tired", "tied")
        } else {
            text
        })
    };
    let played = play_with(&speaker, true, 0.05, None, &mut hear);
    assert!(tries >= 12);
    assert_eq!(played.settled, speaker.text());
    for (_, text) in &played.shown {
        assert!(!text.contains("tied"), "{text}");
        // The fake model writes an x at the end of half a word.
        assert!(!text.ends_with('x'), "{text}");
    }
}

#[test]
fn a_word_two_tries_agree_on_replaces_the_one_shown() {
    let mut listening = Listening::new(true);
    let list = |text: &str| split(text);
    let mut hear = |text: &str, whole| {
        let earlier = std::mem::replace(&mut listening.words, list(text));
        listening.show(&earlier, whole);
        listening.shown.join(" ")
    };
    assert_eq!(hear("I will scare", false), "I will");
    assert_eq!(hear("I will scare you", false), "I will scare");
    assert_eq!(hear("I will scarcely see", false), "I will scare");
    assert_eq!(
        hear("I will scarcely see much", false),
        "I will scarcely see"
    );
    assert_eq!(
        hear("I will scarcely see much.", true),
        "I will scarcely see much."
    );
    // A try that lost the end changes nothing.
    assert_eq!(hear("I will scarcely", true), "I will scarcely see much.");
}

#[test]
fn a_sentence_cut_at_a_pause_is_written_as_one() {
    // The model is slow enough for the text to be settled at the pauses within the sentence.
    let script = "My fellow Americans, 900 ask not what your country can do for you, \
                  1200 ask what you can do for your country.";
    let speaker = Speaker::new(script);
    let played = play(&speaker, true, 0.25, None);
    assert_eq!(played.settled, speaker.text());
    assert!(
        played.kept < speaker.end(),
        "nothing was settled on the way"
    );
}

#[test]
fn names_and_i_keep_their_capitals_after_a_cut() {
    let script = "We went to the harbor with 700 Anna and Tom, 800 I think, before the \
                  storm came 600 over the hills, 700 and Berlin was dark.";
    let speaker = Speaker::new(script);
    for pace in [0.1, 0.2, 0.25, 0.3] {
        assert_eq!(play(&speaker, true, pace, None).settled, speaker.text());
    }
    // A slower model may end a sentence at a pause, but the words are the same.
    for pace in [0.35, 0.5, 0.75] {
        let text = play(&speaker, true, pace, None).settled;
        assert_eq!(keys(&text), keys(&speaker.text()));
    }
}

#[test]
fn the_end_of_the_last_sentence_is_heard() {
    let speaker = Speaker::new(SPEECH);
    // A model that ends a sentence only when it hears some quiet after it.
    let mut hear = |from: usize, to: usize, _: Why| {
        let text = speaker.written(from, to);
        let bare = text.trim_end_matches('.').to_owned();
        let over = to >= speaker.end() + ms(600);
        Some(bare + if over { "." } else { "," })
    };
    for pace in [0.05, 0.1, 0.2, 0.3] {
        let played = play_with(&speaker, true, pace, None, &mut hear);
        assert_eq!(played.settled, speaker.text(), "pace {pace}");
    }
    // Stop leaves no time for that, and one more try is enough.
    let stop = Some(speaker.end() + ms(100));
    let stopped = play_with(&speaker, true, 0.05, stop, &mut hear);
    assert_eq!(keys(&stopped.settled), keys(&speaker.text()));
    let mut never =
        |from: usize, to: usize, _: Why| Some(speaker.written(from, to).replace('.', ","));
    let tries = |played: Played| played.tries;
    let sure = tries(play(&speaker, true, 0.05, None));
    let unsure = tries(play_with(&speaker, true, 0.05, None, &mut never));
    assert!(unsure <= sure + 1, "{unsure} tries, not {sure}");
}

#[test]
fn a_new_sentence_starts_with_a_capital() {
    let written = |settled: &str, first: Option<&str>, text: &str| {
        let mut listening = Listening::new(true);
        listening.settled_last = split(settled).pop();
        listening.first = first.map(str::to_owned);
        listening.in_sentence(split(text)).join(" ")
    };
    // The try before had gone on with a small letter.
    let after = |settled| written(settled, Some("again,"), "Again, the course");
    assert_eq!(after("your back reproaches you"), "again, the course");
    assert_eq!(after("your back reproaches you."), "Again, the course");
    assert_eq!(after("“Does it reproach you?”"), "Again, the course");
    assert_eq!(after("We met at 5 p.m."), "again, the course");
    assert_eq!(written("It was dark", None, "And late."), "and late.");
    assert_eq!(written("It was dark.", None, "And late."), "And late.");
    assert_eq!(written("", None, "And late."), "And late.");
}

#[test]
fn a_slow_model_writes_phrase_by_phrase() {
    let script = "this is the first thing to say 800 here comes the second one 900 \
                  and then a third 700 that is all";
    let speaker = Speaker::new(script);
    let played = play(&speaker, true, 0.75, None);
    assert_eq!(keys(&played.settled), keys(&speaker.text()));
    // The first phrase is there before the last word is said.
    let (at, _) = played
        .shown
        .iter()
        .find(|(_, text)| keys(text).starts_with(&keys("this is the first thing to say")))
        .unwrap();
    assert!(*at < speaker.said.last().unwrap().from);
    // Each sound is heard about once.
    assert!(played.tries <= 8, "{} tries", played.tries);
}

#[test]
fn speech_without_a_pause_is_cut_before_it_gets_too_long() {
    let script: Vec<String> = (0..260).map(|i| format!("w{i}")).collect();
    let speaker = Speaker::new(&script.join(" "));
    for pace in [0.02, 0.2, 0.6] {
        let played = play(&speaker, true, pace, None);
        // A word at a cut can be lost or doubled, not more.
        let text = keys(&played.settled);
        let found = script.iter().filter(|w| text.contains(w)).count();
        assert!(found >= 250, "{found} at {pace}");
        assert!(text.len() <= 270);
        assert!(played.kept < speaker.end() / 2);
    }
}

#[test]
fn a_model_slower_than_speech_falls_behind_but_loses_nothing() {
    let script: Vec<String> = (0..700)
        .map(|i| format!("word{i} {}", if i % 9 == 8 { "700" } else { "" }))
        .collect();
    let speaker = Speaker::new(&script.join(" "));
    for pace in [1.1, 1.6, 3.0] {
        // It is given no more at once than it can take, however much is waiting (see play).
        let played = play(&speaker, true, pace, None);
        assert_eq!(keys(&played.settled), keys(&speaker.text()), "pace {pace}");
        assert!(pace < 1.5 || played.kept > 2 * LONGEST);
    }
}

#[test]
fn an_old_model_writes_once_at_the_end() {
    let speaker = Speaker::new(SPEECH);
    let played = play(&speaker, false, 0.3, None);
    assert_eq!(played.tries, 1);
    assert_eq!(played.settled, speaker.text());
}

#[test]
fn stop_writes_the_rest() {
    let speaker = Speaker::new(SPEECH);
    for live in [true, false] {
        let stop = speaker.end() + ms(100);
        let played = play(&speaker, live, 0.1, Some(stop));
        assert_eq!(played.settled, speaker.text());
    }
}

#[test]
fn silence_writes_nothing() {
    let speaker = Speaker {
        said: Vec::new(),
        voice: 0,
        room: 40,
    };
    let played = play(&speaker, true, 0.1, None);
    assert_eq!((played.settled.as_str(), played.tries), ("", 0));

    let mut listening = Listening::new(true);
    listening.add(&speaker.sound(0, NO_SPEECH - ms(100)));
    assert!(!listening.paused());
    listening.add(&speaker.sound(0, ms(100)));
    assert!(listening.paused());
}

#[test]
fn a_click_is_no_speech() {
    let mut listening = Listening::new(true);
    let quiet = vec![20; ms(500)];
    listening.add(&quiet);
    listening.add(&vec![9000; ms(40)]);
    listening.add(&quiet);
    assert_eq!(listening.speech_from, None);
}

#[test]
fn a_soft_voice_is_heard_in_a_quiet_room() {
    // A normal voice at arm's length is about a hundredth of full scale.
    let mut speaker = Speaker::new(SPEECH);
    speaker.voice = 350;
    speaker.room = 20;
    assert_eq!(play(&speaker, true, 0.1, None).settled, speaker.text());
}

#[test]
fn a_voice_stands_out_in_a_loud_room() {
    let mut speaker = Speaker::new(&format!("4000 {SPEECH} 1000 And more."));
    speaker.voice = 6000;
    speaker.room = 700;
    let played = play(&speaker, true, 0.1, None);
    assert_eq!(keys(&played.settled), keys(&speaker.text()));

    // The dictation ends by itself in that noise too.
    let mut listening = Listening::new(true);
    listening.add(&speaker.sound(0, speaker.end() + END_PAUSE + ms(200)));
    assert!(listening.paused());
}

#[test]
fn someone_who_speaks_at_once_is_heard_from_the_first_word() {
    let mut speaker = Speaker::new(SPEECH);
    let first = speaker.said[0].from;
    for w in &mut speaker.said {
        w.from -= first;
        w.to -= first;
    }
    assert_eq!(play(&speaker, true, 0.1, None).settled, speaker.text());
}

#[test]
fn a_try_that_failed_loses_no_words() {
    let speaker = Speaker::new(SPEECH);
    let mut tries = 0;
    let mut hear = |from: usize, to: usize, why: Why| {
        tries += 1;
        match (why, tries % 3) {
            (Why::Preview, 0) => None,
            (Why::Preview, 1) => Some(String::new()),
            _ => Some(speaker.written(from, to)),
        }
    };
    let played = play_with(&speaker, true, 0.1, None, &mut hear);
    assert_eq!(played.settled, speaker.text());
    // A failed try took no more than a word off the screen.
    let mut most = 0;
    for (_, text) in &played.shown {
        let count = text.split_whitespace().count();
        assert!(count + 1 >= most, "{text}");
        most = most.max(count);
    }
}

#[test]
fn whatever_is_said_every_word_is_written_once() {
    // DICTATION_ROUNDS=5000 for a long run.
    let rounds = std::env::var("DICTATION_ROUNDS").ok();
    let rounds = rounds.and_then(|r| r.parse().ok()).unwrap_or(100);
    let mut seed = 20_u64;
    let mut random = |below: u64| {
        seed = seed
            .wrapping_mul(6_364_136_223_846_793_005)
            .wrapping_add(1_442_695_040_888_963_407);
        (seed >> 33) % below
    };
    for round in 0..rounds {
        let mut script = String::new();
        let count = 1 + random(60);
        for i in 0..count {
            // Every word is different, so that a lost or doubled one shows.
            script += &format!("word{i} ");
            if random(5) == 0 {
                script += &format!("{} ", 100 + random(2400));
            }
        }
        let speaker = Speaker::new(&script);
        let pace = [0.02, 0.08, 0.15, 0.25, 0.4, 0.75, 0.95, 1.3, 2.5][random(9) as usize];
        let stop = (random(3) == 0).then(|| speaker.end() + ms(40) + random(8000) as usize);
        let played = play(&speaker, true, pace, stop);
        assert_eq!(
            keys(&played.settled),
            keys(&speaker.text()),
            "round {round}, pace {pace}: {script}"
        );
    }
}

#[test]
fn the_start_of_a_known_sentence_is_found() {
    let words = |text: &str| split(text);
    let all = words("Ask not what your country can do for you, ask what you can do");
    let found = |part: &str| prefix(&words(part), &all);
    assert_eq!(found("Ask not what your country can do for you."), Some(9));
    assert_eq!(
        found("Asked not what your country can do for you."),
        Some(9)
    );
    assert_eq!(found("Ask not what the country can do."), Some(7));
    assert_eq!(found("Something else entirely was said"), None);
    assert_eq!(found(""), None);
}

#[test]
fn punctuation_on_its_own_belongs_to_the_word_before() {
    assert_eq!(split("one – two « three »"), ["one –", "two «", "three »"]);
}

#[test]
fn text_that_repeats_itself_is_not_believed() {
    assert!(plausible(
        "I am so very tired of being all alone here.",
        3.5
    ));
    assert!(plausible("No, no, no, no!", 1.5));
    assert!(!plausible("And and and and and and", 3.0));
    assert!(!plausible(
        "one two three four five six seven eight nine ten",
        1.0
    ));
    assert!(plausible("", 0.0));
}

#[test]
fn cancelling_wakes_the_one_who_waits() {
    let dictation = Dictation::new(true);
    let other = dictation.clone();
    let waiting = std::thread::spawn(move || {
        struct Deaf;
        impl Ear for Deaf {
            fn hear(&mut self, _: &[f32], _: Why) -> Result<Option<String>, VoiceError> {
                Ok(None)
            }
        }
        other.next_with(&mut Deaf)
    });
    std::thread::sleep(std::time::Duration::from_millis(20));
    dictation.cancel();
    let part = waiting.join().unwrap().unwrap();
    assert_eq!((part.settled.as_str(), part.last), ("", true));
}

#[test]
fn cancelling_while_a_stretch_is_heard_drops_the_sound() {
    let speaker = Speaker::new("one two three four five");
    let dictation = Dictation::new(true);
    dictation.add_sound(speaker.bytes(0, ms(1700)));
    struct Cancels<'a>(&'a Dictation);
    impl Ear for Cancels<'_> {
        fn hear(&mut self, _: &[f32], _: Why) -> Result<Option<String>, VoiceError> {
            self.0.cancel();
            Ok(Some("One two three.".to_owned()))
        }
    }
    let part = dictation.next_with(&mut Cancels(&dictation)).unwrap();
    assert_eq!((part.settled.as_str(), part.open.as_str()), ("", ""));
    assert!(part.last);
    // Nor is the sound kept that was on its way.
    assert!(dictation.add_sound(speaker.bytes(ms(1700), ms(100))).paused);
    assert!(dictation.lock().sound.is_empty());
}

#[test]
fn sound_comes_in_while_a_stretch_is_heard() {
    let speaker = Speaker::new("one two three four five");
    let dictation = Dictation::new(true);
    let level = dictation.add_sound(speaker.bytes(0, ms(1700)));
    assert!(level.level > 0.01 && !level.paused);
    struct Slow<'a>(&'a Dictation, Vec<u8>);
    impl Ear for Slow<'_> {
        fn hear(&mut self, sound: &[f32], _: Why) -> Result<Option<String>, VoiceError> {
            // Would wait forever if the lock were still held.
            self.0.add_sound(std::mem::take(&mut self.1));
            self.0.end_sound();
            Ok(Some(format!("Text of {}.", sound.len() / ms(100))))
        }
    }
    let mut ear = Slow(&dictation, speaker.bytes(ms(1700), ms(2000)));
    let first = dictation.next_with(&mut ear).unwrap();
    // The last word may not be complete yet.
    assert_eq!((first.open.as_str(), first.last), ("Text of", false));
    let second = dictation.next_with(&mut ear).unwrap();
    assert_eq!(
        (second.settled.as_str(), second.last),
        ("Text of 36.", true)
    );
}
