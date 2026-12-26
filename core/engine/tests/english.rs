// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: Apache-2.0 OR MIT

//! The default settings on the real English dictionary: common typos get
//! fixed, words typed right stay, and words the dictionary lacks are mostly
//! left alone. examples/replay.rs measures the same on thousands of words.

use std::path::PathBuf;
use std::sync::{Arc, OnceLock};

use pingolin_keyboard_engine::dictionary::build;
use pingolin_keyboard_engine::wordlist::WordList;
use pingolin_keyboard_engine::{
    Dictionary, GlideOptions, KeyCenter, Point, SuggestOptions, Suggester, Tap,
};

fn suggester() -> &'static Arc<Suggester> {
    static SUGGESTER: OnceLock<Arc<Suggester>> = OnceLock::new();
    SUGGESTER.get_or_init(|| {
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../dictionaries/en-US");
        let read = |name: &str| std::fs::read_to_string(dir.join(name)).unwrap_or_default();
        let list = WordList::parse(
            &read("words.tsv"),
            &read("corrections.tsv"),
            &read("metadata.tsv"),
        )
        .expect("dictionaries/en-US parses");
        let suggester = Suggester::new(Dictionary::new(build(&list).unwrap()).unwrap());
        suggester.set_keys(qwerty());
        suggester
    })
}

/// The same with the word pairs, as the app has it, and the space bar where
/// the app draws it: four keys wide under c, v, b and n.
fn with_pairs() -> &'static Arc<Suggester> {
    static SUGGESTER: OnceLock<Arc<Suggester>> = OnceLock::new();
    SUGGESTER.get_or_init(|| {
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../dictionaries/en-US");
        let read = |name: &str| std::fs::read_to_string(dir.join(name)).unwrap_or_default();
        let list = WordList::parse(
            &read("words.tsv"),
            &read("corrections.tsv"),
            &read("metadata.tsv"),
        )
        .and_then(|l| l.with_pairs(&read("pairs.tsv")))
        .expect("dictionaries/en-US parses");
        let suggester = Suggester::new(Dictionary::new(build(&list).unwrap()).unwrap());
        let mut keys = qwerty();
        keys.push(KeyCenter {
            text: " ".into(),
            x: 5.5,
            y: 1.3 * 3.0 + 0.65,
            width: 4.0,
            height: 1.3,
        });
        suggester.set_keys(keys);
        suggester
    })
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

/// Taps on the key centers for `word`.
fn taps(word: &str) -> Vec<Tap> {
    let keys = qwerty();
    word.chars()
        .map(|c| {
            let lower = c.to_lowercase().next().unwrap();
            let position = keys
                .iter()
                .find(|k| k.text.starts_with(lower))
                .map(|k| Point { x: k.x, y: k.y });
            Tap {
                text: c.to_string(),
                position,
            }
        })
        .collect()
}

fn options(previous: Option<&str>, sentence_start: bool) -> SuggestOptions {
    SuggestOptions {
        autocorrect: true,
        block_offensive: true,
        sentence_start,
        previous_word: previous.map(str::to_owned),
        max_results: 5,
        personal: true,
        recent_words: Vec::new(),
    }
}

/// What a space commits after typing `word` with taps on the key centers.
fn commit(word: &str, sentence_start: bool) -> String {
    let out = suggester().suggest(taps(word), options(None, sentence_start));
    out.autocorrect.unwrap_or(out.typed)
}

/// The same with the word pairs, after `previous`.
fn commit_after(previous: Option<&str>, word: &str, sentence_start: bool) -> String {
    let out = with_pairs().suggest(taps(word), options(previous, sentence_start));
    out.autocorrect.unwrap_or(out.typed)
}

/// Every mismatch at once, so a tuning change shows its whole effect.
fn check(cases: &[(&str, &str)], sentence_start: bool) {
    let wrong: Vec<String> = cases
        .iter()
        .map(|(typed, want)| (typed, want, commit(typed, sentence_start)))
        .filter(|(_, want, got)| got != *want)
        .map(|(typed, want, got)| format!("{typed:?} -> {got:?}, wanted {want:?}"))
        .collect();
    assert!(wrong.is_empty(), "{}", wrong.join("; "));
}

#[test]
fn common_typos_are_fixed() {
    check(
        &[
            ("teh", "the"),
            ("taht", "that"),
            ("adn", "and"),
            ("yuo", "you"),
            ("dont", "don't"),
            ("im", "I'm"),
            ("i", "I"),
            ("recieve", "receive"),
            ("becuase", "because"),
            ("tomorow", "tomorrow"),
            ("wierd", "weird"),
            ("alot", "a lot"),
            ("thnaks", "thanks"),
            ("pleasr", "please"),
            ("monday", "Monday"),
            ("cant", "can't"),
            ("wont", "won't"),
            ("goign", "going"),
            ("realy", "really"),
            ("beleive", "believe"),
            ("hapy", "happy"),
            ("tommorrow", "tomorrow"),
            ("acommodate", "accommodate"),
        ],
        false,
    );
}

#[test]
fn the_capital_of_a_sentence_start_is_kept() {
    check(
        &[("Teh", "The"), ("Realy", "Really"), ("Dont", "Don't")],
        true,
    );
}

#[test]
fn words_typed_right_stay() {
    let words = [
        "the", "hello", "their", "there", "were", "its", "lets", "well", "cafe", "resume",
        "keyboard", "Monday", "receive", "I", "you", "OK",
    ];
    check(&words.map(|w| (w, w)), false);
}

#[test]
fn names_typed_with_a_capital_in_mid_sentence_stay() {
    let names = ["Pingolin", "Zork", "Yasmin", "Okonkwo"];
    check(&names.map(|w| (w, w)), false);
}

#[test]
fn contractions_get_their_apostrophe() {
    // The word list rates most of these far below their real use: a common
    // word one letter away ("there", "you", "want") must not win.
    check(
        &[
            ("hes", "he's"),
            ("shes", "she's"),
            ("theres", "there's"),
            ("thats", "that's"),
            ("whats", "what's"),
            ("whos", "who's"),
            ("youre", "you're"),
            ("youll", "you'll"),
            ("weve", "we've"),
            ("theyre", "they're"),
            ("itll", "it'll"),
            ("wasnt", "wasn't"),
            ("ive", "I've"),
        ],
        false,
    );
    check(&[("Theres", "There's"), ("Hes", "He's")], true);
    // A capital the user typed in mid-sentence makes a name of it.
    check(&[("Hes", "Hes")], false);
    // Words of their own are left alone.
    let words = ["its", "were", "well", "wed", "hell", "shell", "id"];
    check(&words.map(|w| (w, w)), false);
}

#[test]
fn the_word_before_tells_its_from_it_s() {
    assert_eq!(commit_after(None, "Its", true), "It's");
    assert_eq!(commit_after(Some("think"), "its", false), "it's");
    // Where the pairs have "its", or neither, it stays.
    assert_eq!(commit_after(Some("of"), "its", false), "its");
    assert_eq!(commit_after(None, "its", false), "its");
    assert_eq!(commit_after(Some("zebra"), "its", false), "its");
    // "Well" starts sentences too.
    assert_eq!(commit_after(None, "Well", true), "Well");
    assert_eq!(commit_after(Some("they"), "were", false), "were");
}

#[test]
fn the_word_before_tells_a_contraction_from_its_twin() {
    // The pairs have both after the word before, the form with the
    // apostrophe at least three times as often.
    for (previous, typed, want) in [
        ("think", "were", "we're"),
        ("think", "well", "we'll"),
        ("think", "id", "I'd"),
        ("hope", "hell", "he'll"),
        // And the other way round.
        ("they", "were", "were"),
        ("so", "well", "well"),
        ("of", "its", "its"),
    ] {
        assert_eq!(
            commit_after(Some(previous), typed, false),
            want,
            "{previous} {typed}"
        );
    }
    for (typed, want) in [("Lets", "Let's"), ("Id", "I'd"), ("Well", "Well")] {
        assert_eq!(commit_after(None, typed, true), want, "{typed}");
    }
}

#[test]
fn a_missed_space_is_put_back() {
    for (typed, want) in [
        ("inthe", "in the"),
        ("ofthe", "of the"),
        ("tothe", "to the"),
        ("iam", "I am"),
        ("itis", "it is"),
        ("idont", "I don't"),
        ("ihave", "I have"),
        ("doyou", "do you"),
        ("thankyou", "thank you"),
        ("alittle", "a little"),
        ("isa", "is a"),
        // Words past the 16 commonest after "I", such as "love" and "saw".
        ("ilove", "I love"),
        ("isaw", "I saw"),
        ("ifeel", "I feel"),
        ("igot", "I got"),
    ] {
        assert_eq!(commit_after(None, typed, false), want, "{typed}");
    }
    assert_eq!(commit_after(None, "Inthe", true), "In the");
    assert_eq!(commit_after(None, "INTHE", false), "IN THE");
    // One word with a slip in it stays one word.
    for (typed, want) in [("teh", "the"), ("becuase", "because"), ("helo", "hello")] {
        assert_eq!(commit_after(None, typed, false), want, "{typed}");
    }
    // Words the dictionary lacks are not cut in two, though both halves are
    // words: only words the pairs have one after the other are.
    for word in [
        "bitcoin",
        "livestream",
        "blockchain",
        "gameboard",
        "nonsporting",
    ] {
        assert_eq!(commit_after(None, word, false), word);
    }
}

#[test]
fn a_letter_hit_in_place_of_the_space_bar_is_a_space() {
    // "in", then a tap near the lower edge of b, then "the".
    let low_b = Tap {
        text: "b".into(),
        position: Some(Point {
            x: 6.0,
            y: 1.3 * 2.0 + 1.2,
        }),
    };
    let mut typed = taps("in");
    typed.push(low_b);
    typed.extend(taps("the"));
    let out = with_pairs().suggest(typed, options(None, false));
    assert_eq!(out.autocorrect.as_deref(), Some("in the"));
    // The same letters with the b hit in its middle: not a slip onto the bar.
    let out = with_pairs().suggest(taps("inbthe"), options(None, false));
    assert_ne!(out.autocorrect.as_deref(), Some("in the"));
}

/// The words a glide straight through the key centers of `word` gives.
fn glide(word: &str) -> Vec<String> {
    let keys = qwerty();
    let corners: Vec<(f32, f32)> = word
        .chars()
        .filter_map(|c| {
            keys.iter()
                .find(|k| k.text.starts_with(c))
                .map(|k| (k.x, k.y))
        })
        .collect();
    let mut points = Vec::new();
    for w in corners.windows(2) {
        for i in 0..8 {
            let t = i as f32 / 8.0;
            points.push(Point {
                x: w[0].0 + (w[1].0 - w[0].0) * t,
                y: w[0].1 + (w[1].1 - w[0].1) * t,
            });
        }
    }
    let last = corners.last().unwrap();
    points.push(Point {
        x: last.0,
        y: last.1,
    });
    suggester()
        .glide(
            points,
            GlideOptions {
                sentence_start: false,
                previous_word: None,
                max_results: 3,
                personal: true,
                recent_words: Vec::new(),
            },
        )
        .into_iter()
        .map(|c| c.text)
        .collect()
}

#[test]
fn glides_through_the_keys_spell_the_word() {
    let mut wrong = Vec::new();
    for word in [
        "with", "hello", "great", "keyboard", "ships", "about", "people", "thanks", "quiet",
        "zebra",
    ] {
        let found = glide(word);
        if found.first().map(String::as_str) != Some(word) {
            wrong.push(format!("{word} -> {found:?}"));
        }
    }
    assert!(wrong.is_empty(), "{wrong:#?}");
}
