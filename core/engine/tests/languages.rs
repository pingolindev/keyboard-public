// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: Apache-2.0 OR MIT

//! Several languages on at once, on the real word lists: the language being
//! typed comes from the words before, and one language's fixed corrections
//! leave the other's words alone. examples/replay.rs measures the same on
//! held-out sentences with `--languages`.

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, OnceLock};

use pingolin_keyboard_engine::dictionary::build;
use pingolin_keyboard_engine::wordlist::WordList;
use pingolin_keyboard_engine::{
    Dictionary, KeyCenter, Point, PredictOptions, SuggestOptions, Suggester, Tap,
};

/// A language's dictionary, with its word pairs, built once.
fn dictionary(tag: &str) -> Arc<Dictionary> {
    static BUILT: OnceLock<Mutex<HashMap<String, Arc<Dictionary>>>> = OnceLock::new();
    let built = BUILT.get_or_init(|| Mutex::new(HashMap::new()));
    if let Some(d) = built.lock().unwrap().get(tag) {
        return d.clone();
    }
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../dictionaries")
        .join(tag);
    let read = |name: &str| std::fs::read_to_string(dir.join(name)).unwrap_or_default();
    let list = WordList::parse(
        &read("words.tsv"),
        &read("corrections.tsv"),
        &read("metadata.tsv"),
    )
    .and_then(|l| l.with_pairs(&read("pairs.tsv")))
    .expect("the word list parses");
    let d = Dictionary::new(build(&list).unwrap()).unwrap();
    built.lock().unwrap().insert(tag.to_owned(), d.clone());
    d
}

/// The letter keys as the app places them (10 units wide, rows 1.3 tall).
fn qwerty() -> Vec<KeyCenter> {
    let rows: [(&str, f32); 3] = [("qwertyuiop", 0.0), ("asdfghjkl", 0.5), ("zxcvbnm", 1.5)];
    let mut keys = Vec::new();
    for (r, (letters, offset)) in rows.iter().enumerate() {
        for (i, c) in letters.chars().enumerate() {
            keys.push(KeyCenter {
                text: c.to_string(),
                x: offset + i as f32 + 0.5,
                y: 1.3 * r as f32 + 0.65,
                width: 1.0,
                height: 1.3,
            });
        }
    }
    keys
}

/// A suggester with these languages on, the current one first.
fn languages(tags: &[&str]) -> Arc<Suggester> {
    let s = Suggester::new(dictionary(tags[0]));
    s.set_dictionaries(tags.iter().map(|t| dictionary(t)).collect());
    s.set_keys(qwerty());
    s
}

fn words(text: &str) -> Vec<String> {
    text.split_whitespace().map(str::to_owned).collect()
}

/// What a space commits after typing `word` on the key centers, after the
/// words of `before`.
fn commit(s: &Suggester, before: &str, word: &str) -> String {
    let keys = qwerty();
    let taps = word
        .chars()
        .map(|c| {
            let lower = c.to_lowercase().next().unwrap();
            Tap {
                text: c.to_string(),
                position: keys
                    .iter()
                    .find(|k| k.text.starts_with(lower))
                    .map(|k| Point { x: k.x, y: k.y }),
            }
        })
        .collect();
    let recent = words(before);
    let options = SuggestOptions {
        autocorrect: true,
        block_offensive: true,
        sentence_start: recent.is_empty(),
        previous_word: recent.last().cloned(),
        max_results: 5,
        personal: false,
        recent_words: recent,
    };
    let out = s.suggest(taps, options);
    out.autocorrect.unwrap_or(out.typed)
}

#[test]
fn a_fixed_correction_leaves_a_word_of_the_current_language_alone() {
    let german = languages(&["de", "en-US"]);
    assert_eq!(commit(&german, "", "im"), "im");
    assert_eq!(commit(&german, "", "wer"), "wer");
    let french = languages(&["fr", "en-US"]);
    assert_eq!(commit(&french, "", "il"), "il");
    assert_eq!(commit(&french, "", "dont"), "dont");
    // English as the current language keeps its own.
    let english = languages(&["en-US", "de", "fr"]);
    assert_eq!(commit(&english, "", "im"), "I'm");
    assert_eq!(commit(&english, "", "dont"), "don't");
}

#[test]
fn the_words_before_tell_the_language_being_typed() {
    let english = languages(&["en-US", "de"]);
    assert_eq!(commit(&english, "ich bin heute", "im"), "im");
    // Two words are enough where the pairs know them together.
    assert_eq!(commit(&english, "ich bin", "im"), "im");
    assert_eq!(commit(&english, "das Geschenk ist", "fur"), "für");
    assert_eq!(commit(&english, "the cat has soft", "fur"), "fur");
    let german = languages(&["de", "en-US"]);
    assert_eq!(commit(&german, "I think", "im"), "I'm");
    let french = languages(&["en-US", "fr"]);
    assert_eq!(commit(&french, "le livre", "dont"), "dont");
}

#[test]
fn a_word_only_another_language_has_gives_way_to_a_likelier_one() {
    let english = languages(&["en-US", "de"]);
    // German has "hes" and "Theres", rarely: English has "he's" and "there's".
    assert_eq!(commit(&english, "", "hes"), "he's");
    assert_eq!(commit(&english, "", "theres"), "there's");
    // German has "ist" far more often than English has anything like it.
    assert_eq!(commit(&english, "", "ist"), "ist");
}

#[test]
fn predictions_follow_the_language_being_typed() {
    let english = languages(&["en-US", "de"]);
    let first = |before: &str| {
        english
            .predict(PredictOptions {
                sentence_start: true,
                previous_word: None,
                max_results: 3,
                personal: false,
                recent_words: words(before),
            })
            .first()
            .map(|c| c.text.clone())
    };
    assert_eq!(first("Ich bin heute müde."), Some("Ich".to_owned()));
    assert_eq!(first("I am tired today."), Some("I".to_owned()));
}
