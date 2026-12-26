// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: Apache-2.0 OR MIT

//! Dictation: words show while the user speaks.
//!
//! A voice model writes down a stretch of sound; it cannot add a word to what
//! it wrote before. So the sound since the last settled place is heard again
//! as it grows, and each try replaces the text of the one before. When that
//! takes too long, the text up to a pause is settled and not heard again. A
//! model that is slow on this phone writes phrase by phrase, at the pauses.
//!
//! [`Listening`] holds the sound and decides what to hear next. It has no
//! threads and no clock, so tests can play whole dictations. [`Dictation`] is
//! what apps use: one thread records, another waits for text.

use crate::voice::{VoiceError, VoiceModel};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::time::Instant;

/// Samples a second.
pub const RATE: usize = 16_000;

/// Samples in `ms` milliseconds.
const fn ms(ms: usize) -> usize {
    RATE / 1000 * ms
}

/// Loudness is measured in frames of this length.
const FRAME: usize = ms(20);
/// Louder frames in a row that make speech: a click is shorter.
const VOICED_FRAMES: usize = 3;
/// Sound kept before the first loud part: words start softly.
const LEAD: usize = ms(500);
/// Sound after the last loud part that still belongs to the word.
const TAIL: usize = ms(200);
/// Sound in a stretch before its first try, [`LEAD`] included: a model makes
/// things up from less.
const FIRST: usize = ms(900);
/// New sound worth another try.
const STEP: usize = ms(300);
/// Quiet between two words that a stretch of speech can be cut at.
const PAUSE: usize = ms(300);
/// Sound after a pause that holds the next word.
const NEXT_WORD: usize = ms(500);
/// Quiet after which a slow model writes the phrase before it.
const PHRASE: usize = ms(600);
/// Quiet after the last word that tells a model whether the sentence is over.
const SENTENCE: usize = ms(700);
/// So much of a word may have been said before it counts as speech.
const ONSET: usize = ms(200);
/// A stretch cut at a pause between two words is at least this long.
const SETTLE_MIN: usize = ms(1500);
/// The longest stretch a live model hears at once. Whisper models take 30 seconds.
const LONGEST: usize = ms(28_000);
/// Seconds a try may take. Above the first, the text is settled up to a
/// pause; above the second, a stretch is no longer heard whole.
const SETTLE_AFTER: f32 = 0.8;
const TRY_AT_MOST: f32 = 2.0;
/// Every try takes as long as if there were this much more sound.
const EXTRA: usize = ms(1_000);
/// Quiet that ends a dictation, and the wait for a first word.
const END_PAUSE: usize = ms(3_000);
const NO_SPEECH: usize = ms(10_000);

/// Turns sound into text: a voice model, or a stand-in in tests.
pub trait Ear {
    /// The words in `sound`, or None when they make no sense.
    fn hear(&mut self, sound: &[f32], why: Why) -> Result<Option<String>, VoiceError>;
}

/// Why a stretch is heard.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Why {
    /// The user may go on: another try can follow.
    Preview,
    /// This is what stays.
    Settle,
}

/// What to do next.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Step {
    /// Wait for more sound.
    Wait,
    /// Hear the sound between two places.
    Hear { from: usize, to: usize, why: Why },
    /// The user has stopped, and all that was said is written.
    Done,
}

/// Tells speech from quiet. What counts as quiet depends on the room: speech
/// has to stand out from the quietest tenth of a second not long ago.
#[derive(Debug, Default)]
struct Loudness {
    /// Samples of a frame not complete yet: their squares and count.
    sum: f64,
    count: usize,
    /// Frames of the current tenth of a second.
    block: Vec<f32>,
    /// Loudness of the last tenths of a second.
    blocks: VecDeque<f32>,
    seen: usize,
}

impl Loudness {
    /// Tenths of a second looked back on.
    const BACK: usize = 40;
    /// The quietest that can be speech, and a quiet room, as parts of full scale.
    const FLOOR: f32 = 0.003;
    const QUIET_ROOM: f32 = 0.004;
    /// Speech is this much louder than the quiet.
    const ABOVE: f32 = 3.0;

    /// Adds a sample. At the end of a frame, its loudness and whether it stands out.
    fn add(&mut self, sample: i16) -> Option<(f32, bool)> {
        let s = f64::from(sample) / 32768.0;
        self.sum += s * s;
        self.count += 1;
        if self.count < FRAME {
            return None;
        }
        let level = (self.sum / self.count as f64).sqrt() as f32;
        self.sum = 0.0;
        self.count = 0;
        let loud = level > self.threshold();
        self.block.push(level);
        if self.block.len() == 5 {
            let mean = (self.block.iter().map(|l| l * l).sum::<f32>() / 5.0).sqrt();
            self.block.clear();
            self.blocks.push_back(mean);
            self.seen += 1;
            if self.blocks.len() > Self::BACK {
                self.blocks.pop_front();
            }
        }
        Some((level, loud))
    }

    fn threshold(&self) -> f32 {
        let mut quiet = self.blocks.iter().copied().fold(f32::INFINITY, f32::min);
        if !quiet.is_finite() || self.seen < Self::BACK / 2 {
            // Someone who speaks at once leaves no quiet to compare with.
            quiet = quiet.min(Self::QUIET_ROOM);
        }
        let peak = self.blocks.iter().copied().fold(0.0, f32::max);
        let mut limit = quiet * Self::ABOVE;
        if peak > quiet * 4.0 {
            // Speech without a pause raises the quietest part: stay well below the loudest.
            limit = limit.min(peak * 0.3);
        }
        limit.max(Self::FLOOR)
    }
}

/// Quiet between two words.
#[derive(Debug, Clone, Copy)]
struct Pause {
    from: usize,
    to: usize,
}

impl Pause {
    fn middle(self) -> usize {
        self.from + (self.to - self.from) / 2
    }
}

/// The words before a pause, from a try that ended in it.
#[derive(Debug)]
struct Phrase {
    /// Where the pause begins.
    end: usize,
    words: Vec<String>,
}

/// New text. [`Self::settled`] stays, [`Self::open`] is replaced by the next part's.
#[derive(Debug, Clone, Default, PartialEq, Eq, uniffi::Record)]
pub struct DictationPart {
    pub settled: String,
    pub open: String,
    /// Nothing comes after this part.
    pub last: bool,
}

/// The sound of a dictation and the text made of it. Places in the sound are
/// samples from its start.
#[derive(Debug)]
pub struct Listening {
    /// The sound from `base` on: what was settled before it is dropped.
    sound: Vec<i16>,
    base: usize,
    loudness: Loudness,
    voiced: usize,
    /// Where speech begins, and where the last of it ends.
    speech_from: Option<usize>,
    spoken_until: usize,
    pauses: Vec<Pause>,
    phrases: Vec<Phrase>,
    /// Whether text can be written while the user speaks.
    live: bool,
    ended: bool,
    /// The sound from here on is not settled.
    open_from: usize,
    /// Where the last try ended.
    tried_to: usize,
    /// The words made of the open stretch so far, and where the try that found them ended.
    words: Vec<String>,
    words_to: usize,
    /// What of them is on the screen.
    shown: Vec<String>,
    /// All speech up to here is in [`Self::words`] or settled.
    covered: usize,
    /// How the first word of the open stretch was written within its sentence.
    first: Option<String>,
    /// The last settled word.
    settled_last: Option<String>,
    /// Seconds a second of sound takes to hear.
    pace: Option<f32>,
}

impl Listening {
    pub fn new(live: bool) -> Self {
        Listening {
            sound: Vec::new(),
            base: 0,
            loudness: Loudness::default(),
            voiced: 0,
            speech_from: None,
            spoken_until: 0,
            pauses: Vec::new(),
            phrases: Vec::new(),
            live,
            ended: false,
            open_from: 0,
            tried_to: 0,
            words: Vec::new(),
            words_to: 0,
            shown: Vec::new(),
            covered: 0,
            first: None,
            settled_last: None,
            pace: None,
        }
    }

    fn len(&self) -> usize {
        self.base + self.sound.len()
    }

    /// Adds sound. How loud it is, 0 to 1.
    pub fn add(&mut self, sound: &[i16]) -> f32 {
        let mut loudest: f32 = 0.0;
        for &sample in sound {
            self.sound.push(sample);
            let Some((level, loud)) = self.loudness.add(sample) else {
                continue;
            };
            loudest = loudest.max(level);
            self.voiced = if loud { self.voiced + 1 } else { 0 };
            if self.voiced < VOICED_FRAMES {
                continue;
            }
            let now = self.len();
            let start = now - self.voiced * FRAME;
            match self.speech_from {
                None => {
                    let from = start.saturating_sub(LEAD);
                    self.speech_from = Some(from);
                    self.open_from = from;
                }
                Some(_) if self.voiced == VOICED_FRAMES => {
                    if start >= self.spoken_until + PAUSE {
                        self.pauses.push(Pause {
                            from: self.spoken_until,
                            to: start,
                        });
                    }
                }
                Some(_) => {}
            }
            self.spoken_until = now;
        }
        loudest
    }

    /// The user stopped speaking a while ago, or never started.
    pub fn paused(&self) -> bool {
        match self.speech_from {
            Some(_) => self.len() >= self.spoken_until + END_PAUSE,
            None => self.len() >= NO_SPEECH,
        }
    }

    /// No more sound comes.
    pub fn end(&mut self) {
        self.ended = true;
    }

    /// The seconds it takes to hear so much sound.
    fn cost(&self, samples: usize) -> f32 {
        self.pace.unwrap_or(0.0) * (samples + EXTRA) as f32 / RATE as f32
    }

    pub fn next(&self) -> Step {
        if self.speech_from.is_none() {
            return if self.ended { Step::Done } else { Step::Wait };
        }
        let (from, now) = (self.open_from, self.len());
        let unheard = self.spoken_until > self.covered || self.end_unsure();
        if self.ended {
            if !unheard {
                return Step::Done;
            }
            let to = if self.live && now - from > LONGEST {
                self.part(from)
            } else {
                now
            };
            let why = Why::Settle;
            return Step::Hear { from, to, why };
        }
        if !self.live || !unheard || now - from < FIRST {
            return Step::Wait;
        }
        let settle = |to| Step::Hear {
            from,
            to,
            why: Why::Settle,
        };
        let length = now - from;
        if self.cost(length) > SETTLE_AFTER || length > LONGEST * 3 / 4 {
            // Best at a pause the last try heard past: it knows how the sentence goes on.
            if let Some(to) = self.cut(from, self.words_to) {
                return settle(to);
            }
        }
        if self.cost(length) <= TRY_AT_MOST && length <= LONGEST {
            if now < self.tried_to + STEP {
                return Step::Wait;
            }
            let why = Why::Preview;
            return Step::Hear { from, to: now, why };
        }
        // Too long to hear whole. A phrase that is known already is left out;
        // else one is heard on its own.
        if let Some((pause, _)) = self.known_phrase(now) {
            let from = pause.middle();
            let to = now.min(from + LONGEST);
            let why = Why::Preview;
            return Step::Hear { from, to, why };
        }
        if length > LONGEST {
            return settle(self.part(from));
        }
        if let Some(to) = self.cut(from, now) {
            return settle(to);
        }
        if now >= self.spoken_until + PHRASE {
            // The next word may be starting: it is heard whole later.
            return settle((now - ONSET).min(self.spoken_until + SENTENCE));
        }
        Step::Wait
    }

    /// The last try heard so little after the last word that it wrote no end
    /// of the sentence, and by now there is more to hear.
    fn end_unsure(&self) -> bool {
        let quiet = self.spoken_until + SENTENCE;
        let open = |w: &String| !ends_sentence(w);
        self.tried_to < quiet && self.len() >= quiet && self.words.last().is_some_and(open)
    }

    /// The longest pause with the next word after it, in the sound up to
    /// `end`, that a try has ended in: the words before it are known.
    fn known_phrase(&self, end: usize) -> Option<(Pause, &Phrase)> {
        self.pauses
            .iter()
            .filter(|p| p.from >= self.open_from + SETTLE_MIN && p.to + NEXT_WORD <= end)
            .filter_map(|p| Some((*p, self.phrases.iter().find(|f| f.end == p.from)?)))
            .max_by_key(|(p, _)| p.to - p.from)
    }

    /// Where to cut a stretch that grew long: the longest pause that has the
    /// next word after it, in the sound up to `end`.
    fn cut(&self, from: usize, end: usize) -> Option<usize> {
        self.pauses
            .iter()
            .filter(|p| p.from >= from + SETTLE_MIN && p.to + NEXT_WORD <= end)
            .max_by_key(|p| p.to - p.from)
            .map(|p| p.middle())
    }

    /// Where to end the first part of a stretch that is too long for a model:
    /// at a pause, or else where it is quietest.
    fn part(&self, from: usize) -> usize {
        let end = from + LONGEST;
        self.cut(from, end)
            .unwrap_or_else(|| self.quietest(from + LONGEST / 2, end))
    }

    /// The middle of the quietest tenth of a second between two places.
    fn quietest(&self, from: usize, to: usize) -> usize {
        let block = ms(100);
        let power = |at: usize| -> f64 {
            self.sound[at - self.base..at - self.base + block]
                .iter()
                .map(|&s| f64::from(s) * f64::from(s))
                .sum()
        };
        (from..to.min(self.len()) - block)
            .step_by(block / 2)
            .min_by(|&a, &b| power(a).total_cmp(&power(b)))
            .map_or(to, |at| at + block / 2)
    }

    /// The sound between two places.
    pub fn stretch(&self, from: usize, to: usize) -> Vec<f32> {
        self.sound[from - self.base..to - self.base]
            .iter()
            .map(|&s| f32::from(s) / 32768.0)
            .collect()
    }

    /// Takes the text of a stretch [`Self::next`] asked to hear, and the
    /// seconds that took. What to show now.
    pub fn heard(
        &mut self,
        from: usize,
        to: usize,
        why: Why,
        text: Option<&str>,
        seconds: f32,
    ) -> DictationPart {
        let pace = seconds * RATE as f32 / (to - from + EXTRA) as f32;
        self.pace = Some(self.pace.map_or(pace, |p| (p + pace) / 2.0));
        // No words where there were some: the try failed, and the words so far stay.
        let text = text.filter(|t| !t.trim().is_empty() || self.words.is_empty());
        self.tried_to = to;
        let mut before = Vec::new();
        if from > self.open_from {
            // The stretch starts after a phrase that is known already.
            if let Some((_, phrase)) = self.known_phrase(to) {
                self.words = phrase.words.clone();
            }
            before = self.settle(self.words.len(), from);
        }
        let mut settled = match (why, text) {
            (Why::Preview, None) => Vec::new(),
            (Why::Preview, Some(text)) => {
                let words = self.in_sentence(split(text));
                let earlier = std::mem::replace(&mut self.words, words);
                self.words_to = to;
                self.covered = to.saturating_sub(TAIL);
                let whole = self.remember_phrase();
                self.show(&earlier, whole);
                self.settle_phrase()
            }
            (Why::Settle, text) => {
                let new = self.in_sentence(split(text.unwrap_or_default()));
                let count = match (new.is_empty(), self.words_to > to) {
                    // The last try heard past this cut: it knows how the sentence goes on.
                    (true, true) => Some(0),
                    (false, true) => prefix(&new, &self.words),
                    (true, false) => Some(self.words.len()),
                    (false, false) => None,
                };
                if let Some(count) = count {
                    self.settle(count, to)
                } else {
                    self.words = new;
                    self.settle(self.words.len(), to)
                }
            }
        };
        settled.splice(0..0, before);
        let last = self.next() == Step::Done;
        if last {
            settled.append(&mut self.words);
            self.shown.clear();
            self.drop_sound();
        }
        DictationPart {
            settled: settled.join(" "),
            open: self.open(),
            last,
        }
    }

    /// Settles the first `count` words, which were said before `to`.
    fn settle(&mut self, count: usize, to: usize) -> Vec<String> {
        let settled: Vec<String> = self.words.drain(..count).collect();
        self.first = self.words.first().cloned();
        let shown = prefix(&settled, &self.shown).unwrap_or(count);
        self.shown.drain(..shown.min(self.shown.len()));
        if let Some(last) = settled.last() {
            self.settled_last = Some(last.clone());
        }
        self.open_from = to;
        if self.words.is_empty() {
            self.covered = to;
            self.words_to = to;
        }
        self.tried_to = self.tried_to.min(self.covered.max(to));
        self.pauses.retain(|p| p.from >= to);
        self.phrases.retain_mut(|p| {
            let known = prefix(&settled, &p.words).filter(|_| p.end >= to);
            p.words.drain(..known.unwrap_or(0));
            known.is_some()
        });
        self.sound.drain(..to - self.base);
        self.base = to;
        settled
    }

    /// Puts the last try's words on the screen, so that they change little:
    /// the word being said waits until the next try, and a word that was shown
    /// changes once two tries agree on it. `earlier`: the words of the try
    /// before. `whole`: the last try ended in a pause.
    fn show(&mut self, earlier: &[String], whole: bool) {
        let agreed = alike(earlier, &self.words);
        let mut count = self.words.len();
        if !whole && agreed < count {
            count -= 1;
        }
        let words = &self.words[..count];
        let kept = alike(&self.shown, words);
        if kept == self.shown.len() || (agreed > kept && count > kept) {
            self.shown = words.to_vec();
        }
    }

    /// If the last try ended in a pause, its words are those before the pause.
    /// Whether it did.
    fn remember_phrase(&mut self) -> bool {
        let to = self.words_to;
        let known = self
            .pauses
            .iter()
            .find(|p| (p.from + TAIL..=p.to).contains(&to))
            .map(|p| p.from);
        let now = (to >= self.spoken_until + TAIL).then_some(self.spoken_until);
        if let Some(end) = known.or(now) {
            self.phrases.retain(|p| p.end != end);
            let words = self.words.clone();
            self.phrases.push(Phrase { end, words });
            return true;
        }
        false
    }

    /// Once hearing the open stretch takes long, settles it up to a pause the
    /// last try heard past: the words before it are known without another try.
    fn settle_phrase(&mut self) -> Vec<String> {
        let length = self.words_to - self.open_from;
        if self.cost(length) <= SETTLE_AFTER && length <= LONGEST * 3 / 4 {
            return Vec::new();
        }
        let Some((pause, phrase)) = self.known_phrase(self.words_to) else {
            return Vec::new();
        };
        match prefix(&phrase.words, &self.words) {
            Some(count) => self.settle(count, pause.middle()),
            None => Vec::new(),
        }
    }

    /// All is written: the sound is not kept any longer.
    fn drop_sound(&mut self) {
        self.base = self.len();
        self.sound = Vec::new();
    }

    /// The text not settled yet, once all that was said is written.
    pub fn rest(&mut self) -> DictationPart {
        self.drop_sound();
        DictationPart {
            settled: std::mem::take(&mut self.words).join(" "),
            open: String::new(),
            last: true,
        }
    }

    /// The open stretch as shown, without a period, comma or dash at its end:
    /// it would disappear again when the sentence goes on.
    fn open(&self) -> String {
        let text = self.shown.join(" ");
        text.trim_end_matches(['.', ',', '…', '-', ' ']).to_owned()
    }

    /// Models start every text with a capital. Within a sentence the first
    /// word is written as the try before had it, or with a small letter.
    fn in_sentence(&self, mut words: Vec<String>) -> Vec<String> {
        let Some(word) = words.first_mut() else {
            return words;
        };
        let within = match (&self.first, &self.settled_last) {
            // A new sentence, even if the try before went on with a small letter.
            (_, Some(last)) if ends_sentence(last) => false,
            (Some(first), _) if same(first, word) => starts_small(first),
            (Some(first), _) if !starts_small(first) => false,
            (_, Some(last)) => !last.ends_with(':'),
            (_, None) => false,
        };
        if within
            && !always_capital(word)
            && let Some(at) = word.find(char::is_alphabetic)
        {
            let (mark, rest) = word.split_at(at);
            let mut chars = rest.chars();
            let small = chars.next().into_iter().flat_map(char::to_lowercase);
            *word = mark.chars().chain(small).chain(chars).collect();
        }
        words
    }
}

/// The words of a text, each with the punctuation at it.
fn split(text: &str) -> Vec<String> {
    let mut words: Vec<String> = Vec::new();
    for token in text.split_whitespace() {
        match words.last_mut() {
            // A dash or quote of its own stays with the word before it.
            Some(last) if key(token).is_empty() => {
                last.push(' ');
                last.push_str(token);
            }
            _ => words.push(token.to_owned()),
        }
    }
    words
}

/// The letters and digits of a word, in lower case.
fn key(word: &str) -> String {
    word.chars()
        .filter(|c| c.is_alphanumeric())
        .flat_map(char::to_lowercase)
        .collect()
}

fn same(a: &str, b: &str) -> bool {
    key(a) == key(b)
}

fn starts_small(word: &str) -> bool {
    word.chars()
        .find(|c| c.is_alphanumeric())
        .is_none_or(|c| !c.is_uppercase())
}

/// Whether a sentence ends with this word. "p.m." can stand in the middle of one.
fn ends_sentence(word: &str) -> bool {
    let word = word.trim_end_matches(['"', '”', '’', '»', ')', ' ']);
    word.ends_with(['!', '?', '…']) || word.strip_suffix('.').is_some_and(|w| !w.contains('.'))
}

/// "I", "I'm" and abbreviations keep their capital.
fn always_capital(word: &str) -> bool {
    let letters: Vec<char> = word.chars().filter(|c| c.is_alphabetic()).collect();
    let i = word == "I" || word.starts_with("I'") || word.starts_with("I’");
    i || (letters.len() > 1 && letters.iter().all(|c| c.is_uppercase()))
}

/// How many words two texts have in common from the start.
fn alike(a: &[String], b: &[String]) -> usize {
    a.iter().zip(b).take_while(|(a, b)| same(a, b)).count()
}

/// How many words at the start of `all` are the words `part`, which were
/// heard on their own. None when they are too different to tell.
fn prefix(part: &[String], all: &[String]) -> Option<usize> {
    if part.is_empty() || all.is_empty() {
        return None;
    }
    let (part, all): (Vec<String>, Vec<String>) = (
        part.iter().map(|w| key(w)).collect(),
        all.iter().map(|w| key(w)).collect(),
    );
    let mut row: Vec<usize> = (0..=all.len()).collect();
    for (i, a) in part.iter().enumerate() {
        let mut next = vec![i + 1];
        for (j, b) in all.iter().enumerate() {
            let change = row[j] + usize::from(a != b);
            next.push(change.min(row[j + 1] + 1).min(next[j] + 1));
        }
        row = next;
    }
    let last = part.last();
    let best = (1..=all.len()).min_by_key(|&count| {
        let ends_alike = all.get(count - 1) == last;
        (row[count], !ends_alike, count.abs_diff(part.len()))
    })?;
    (row[best] * 5 <= part.len() * 2).then_some(best)
}

/// Whether a text can have been said in so many seconds: a model that loses
/// the thread repeats itself.
pub fn plausible(text: &str, seconds: f32) -> bool {
    let words: Vec<String> = text.split_whitespace().map(key).collect();
    if words.len() as f32 > 3.0 + seconds * 6.0 {
        return false;
    }
    words.windows(5).all(|w| w.iter().any(|x| *x != w[0]))
}

/// How loud the sound is, and whether the dictation is over.
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct SoundLevel {
    /// 0 to 1.
    pub level: f32,
    /// The user stopped speaking a while ago, or never started.
    pub paused: bool,
}

/// One dictation. A thread records and hands over the sound, and can start
/// before the model is loaded; another asks for the text.
#[derive(uniffi::Object)]
pub struct Dictation {
    listening: Mutex<Listening>,
    more: Condvar,
    cancelled: Arc<AtomicBool>,
}

impl std::fmt::Debug for Dictation {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Dictation").finish_non_exhaustive()
    }
}

#[uniffi::export]
impl Dictation {
    /// `live`: the model can hear short stretches by themselves, so text comes
    /// while the user speaks. Else it comes once, at the end.
    #[uniffi::constructor]
    pub fn new(live: bool) -> Arc<Self> {
        Arc::new(Dictation {
            listening: Mutex::new(Listening::new(live)),
            more: Condvar::new(),
            cancelled: Arc::new(AtomicBool::new(false)),
        })
    }

    /// Adds sound: 16 kHz mono 16-bit samples, little-endian (what Android records).
    pub fn add_sound(&self, pcm: Vec<u8>) -> SoundLevel {
        let samples: Vec<i16> = pcm
            .chunks_exact(2)
            .map(|b| i16::from_le_bytes([b[0], b[1]]))
            .collect();
        let mut listening = self.lock();
        if self.cancelled.load(Ordering::Relaxed) {
            let (level, paused) = (0.0, true);
            return SoundLevel { level, paused };
        }
        let level = listening.add(&samples);
        let paused = listening.paused();
        drop(listening);
        self.more.notify_all();
        SoundLevel { level, paused }
    }

    /// No more sound comes: the rest is written.
    pub fn end_sound(&self) {
        self.lock().end();
        self.more.notify_all();
    }

    /// Stops at once, and drops the sound. [`Self::next_part`] returns an
    /// empty last part.
    pub fn cancel(&self) {
        self.cancelled.store(true, Ordering::Relaxed);
        *self.lock() = Listening::new(false);
        self.more.notify_all();
    }

    /// Waits until there is new text, and returns it. `language`: a whisper
    /// language code ("en", "de"), or None to detect it.
    pub fn next_part(
        &self,
        model: Arc<VoiceModel>,
        language: Option<String>,
        threads: u32,
    ) -> Result<DictationPart, VoiceError> {
        let live = self.lock().live;
        let mut ear = ModelEar {
            model: &model,
            language,
            threads,
            fit: live,
            cancelled: &self.cancelled,
        };
        self.next_with(&mut ear)
    }
}

impl Dictation {
    fn lock(&self) -> MutexGuard<'_, Listening> {
        self.listening.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn next_with(&self, ear: &mut dyn Ear) -> Result<DictationPart, VoiceError> {
        let over = DictationPart {
            last: true,
            ..DictationPart::default()
        };
        let mut listening = self.lock();
        loop {
            if self.cancelled.load(Ordering::Relaxed) {
                return Ok(over);
            }
            match listening.next() {
                Step::Done => return Ok(listening.rest()),
                Step::Wait => {
                    listening = self.more.wait(listening).unwrap_or_else(|e| e.into_inner());
                }
                Step::Hear { from, to, why } => {
                    let sound = listening.stretch(from, to);
                    drop(listening);
                    let began = Instant::now();
                    let text = ear.hear(&sound, why);
                    let seconds = began.elapsed().as_secs_f32();
                    // Asked with the lock held: cancelling drops the sound these places are in.
                    let mut listening = self.lock();
                    if self.cancelled.load(Ordering::Relaxed) {
                        return Ok(over);
                    }
                    let text = text?;
                    return Ok(listening.heard(from, to, why, text.as_deref(), seconds));
                }
            }
        }
    }
}

/// A voice model as an [`Ear`].
struct ModelEar<'a> {
    model: &'a VoiceModel,
    language: Option<String>,
    threads: u32,
    fit: bool,
    cancelled: &'a Arc<AtomicBool>,
}

impl Ear for ModelEar<'_> {
    fn hear(&mut self, sound: &[f32], why: Why) -> Result<Option<String>, VoiceError> {
        let seconds = sound.len() as f32 / RATE as f32;
        let hear = |fit| {
            self.model.write_down(
                sound,
                self.language.clone(),
                self.threads,
                fit,
                self.cancelled,
            )
        };
        let text = hear(self.fit)?;
        if !self.fit || plausible(&text, seconds) {
            return Ok(Some(text));
        }
        match why {
            Why::Preview => Ok(None),
            // With silence up to half a minute, as Whisper was made for: slower, but reliable.
            Why::Settle => Ok(Some(hear(false)?)),
        }
    }
}

#[cfg(test)]
#[path = "dictation_tests.rs"]
mod tests;
