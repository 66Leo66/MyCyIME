#pragma once
// CyIME (2026-12-14, P0 "学了以后越打越差"): what a learned word weighs.
//
// Before, a learned word had a weight of its own (librime's formula_p: commit share plus a recency term) that was
// never on the dictionary's scale, and three rules stood in for the comparison the two scales could not make: a
// learned word took the dictionary word's place in the sentence graph (ScriptTranslation::EnrollEntries), came before
// every dictionary word of the same letters (PrepareCandidate), and kept its sentence away from the sentence model
// (T9RescoreSentences kv_ok). With his own user dictionary the 650 public chat sentences lost 37 first choices on 26
// keys (544 -> 507): 的 weighed -3.70 as a learned word against -0.34 in the dictionary, and 是 -5.14 against -1.33.
//
// Now the picks are evidence added to the dictionary's own estimate, in the dictionary's units. evidence is the
// word's long-run use (UserDbValue::LongEvidence: each pick 1, fading by e every 4,000 commits). A pick says two
// things, and each is counted where it applies:
//
// 1. "These letters, typed alone, were this word." Among the words of the same letters the dictionary's shares are
//    worth `code_prior` commits (t9/learned_code_prior) and each pick adds one:
//      P(word | letters) = (code_prior * P_dictionary(word) / Z + evidence) / (code_prior + all evidence)
//    with Z the dictionary's sum over the words of these letters; in the dictionary's units that is
//      P(word) = P_dictionary(word) + evidence * Z / code_prior            (LearnedCodeWeight)
//    This weighs the word in the list of the words of its letters (DictEntry::weight).
// 2. "This word is used." Inside a sentence the letters are only part of the input and the words around decide, so
//    the pick counts as one use among all the user's commits, against a dictionary worth `prior` commits
//    (t9/learned_evidence_prior):
//      P(word) = P_dictionary(word) + evidence / prior                     (LearnedWeight)
//    This weighs the word in the sentence graph (DictEntry::sentence_weight).
//
// A learned word is then never below the same dictionary word, a word picked once moves a little and a word picked
// often moves a lot, picking the other word back the same number of times restores the order, and both weights are
// compared with dictionary weights like any other. Nothing else is given to a learned word.
//
// Two more places count the same picks (2026-12-15, nine keys):
//
// 3. The word model scores a text and knows no readings, so what the picks add to its score is measured from the
//    likelier of the dictionary's weight for this reading and the model's own ln P(text) (LearnedTextBonus). Measured
//    from the reading alone, a rare reading of a common character picked a few times (呢 read ni) gained e^4 on top
//    of the model's score for the character, and on nine keys, where 64 also ends every -ing and -ong, whole words
//    of two syllables came out as a shorter word and 呢.
// 4. Nine keys spell several readings with the same keys (2464: bing, ai ni), so 1. is taken over everything the
//    keys can be: among the sentences and words of the whole input their scores are worth `code_prior` picks and a
//    pick of a word that reads all the keys adds one (LearnedKeysScore). This takes the place of the nine-key
//    decoder's own rules for learned words (the word picked most took t9/ngram_user_input_weight of the other
//    words' probability, a word picked once waited behind a word twenty times as frequent), which read the old
//    weights. His dictionary, cloud replay of d22d6713b: 650 chat sentences fresh 485, old rules 483, now 486; his
//    own later commits (2,500, the dictionary of 10-30 predicting what he committed after) fresh 71.1%, old rules
//    73.1%, now 76.9% first, top-four score 79.1 / 81.7 / 83.6.
//
// How much one pick is worth (`code_prior`, the same number on every layout): 10, so a pick is a tenth of what its
// letters or keys can be and a word picked once or twice does not pass a word that is clearly more usual. It was 3
// at first, a third for each pick, which is "picked once, first from then on" for all but the commonest word of the
// letters: with a seed user dictionary (tools/ime_lab/make_user_dict_seed.py --seed 20261009) on the daily-chat
// fixture, nine keys gave a word picked twice (9426) the place of a word the model finds many times likelier, and 27
// first choices that a new install has were lost (26 keys 6, 14 keys 7). With 10: 4, 1 and 1, each to a word picked
// four times or more. His own later commits, first choice by 3 / 10 / 30 / 100: nine keys 77.6 / 76.9 / 76.8 /
// 73.9%, 26 keys 89.1 / 89.1 / 89.1 / 87.8%, 14 keys 80.2 / 80.2 / 78.6 / 77.4%; 10 is the largest that costs him
// nothing on the layout he types on (14 keys). scripts/learning_gate.py replays the seed dictionary too and fails
// when a word picked three times or fewer takes a first choice from a new install.
//
// Header only, no Rime types: unit tested in t9_test (test/learned_evidence_test.cc), which the native P0 gate runs.
#include <algorithm>
#include <cmath>
#include <limits>

namespace cyime {

// A dictionary weight this low or lower stands for "the dictionary does not know the word" when a bonus is taken
// (ln 1e-6, a count of 100 in 1e8: the level under which t9_sentence_rescore.cc does not trust a dictionary word).
constexpr double kUnknownWordWeight = -13.815510557964274;

// ln(exp(dictionary_weight) + user), never below dictionary_weight (not even by rounding).
inline double AddEvidence(double dictionary_weight, double user) {
  if (!(user > 0)) return dictionary_weight;
  if (!std::isfinite(dictionary_weight)) return std::log(user);
  const double ratio = user * std::exp(-dictionary_weight);
  return std::isfinite(ratio) ? dictionary_weight + std::log1p(ratio) : std::log(user);
}

// ln P(word) with the evidence added (2. above). `dictionary_weight` is the dictionary's ln P (not finite: not a
// dictionary word, and without a pick the result is not finite either), `evidence` >= 0, `prior_commits` > 0.
inline double LearnedWeight(double dictionary_weight, double evidence, double prior_commits) {
  return AddEvidence(dictionary_weight, std::max(0.0, evidence) / prior_commits);
}

// ln P(word) among the words of its letters (1. above). `code_sum` is the dictionary's summed P over the words of the
// same letters (0: it has none), `code_prior` > 0. Never below LearnedWeight: a pick of the letters is also a use.
inline double LearnedCodeWeight(double dictionary_weight, double evidence, double code_sum, double code_prior,
                                double prior_commits) {
  const double per_pick = std::max(code_sum > 0 ? code_sum / code_prior : 0.0, 1.0 / prior_commits);
  return AddEvidence(dictionary_weight, std::max(0.0, evidence) * per_pick);
}

// How much the evidence raised the word over what the dictionary alone gave it (>= 0, ln units): the share of the
// learned weight a scorer that has its own estimate of the word (the word model) adds on top of that estimate.
inline double LearnedBonus(double dictionary_weight, double learned_weight) {
  const double base = std::isfinite(dictionary_weight) ? std::max(dictionary_weight, kUnknownWordWeight)
                                                        : kUnknownWordWeight;
  return std::isfinite(learned_weight) ? std::max(0.0, learned_weight - base) : 0.0;
}

// 3. above: `bonus` is LearnedBonus of a word whose picks came to `user` = evidence / prior_commits (a probability),
// `model_weight` the scorer's own ln P of the text (not finite: it has none). The bonus measured from the likelier of
// the two estimates; never above `bonus`, never below 0.
inline double LearnedTextBonus(double bonus, double user, double model_weight) {
  if (!(bonus > 0) || !(user > 0)) return std::max(0.0, bonus);
  const double measured_from = std::log(user) - std::log(std::expm1(bonus));
  if (!(model_weight > measured_from)) return bonus;
  return std::log1p(user * std::exp(-model_weight));
}

// 4. above: the score (ln P) of a sentence or word that reads all the keys, with its picks added. `keys_sum` is ln of
// the summed P of everything these keys were decoded as, `code_prior` what that sum is worth in picks. Never below
// `score`. A word then needs code_prior * (the share of the line before it less its own) picks to pass that line.
inline double LearnedKeysScore(double score, double evidence, double keys_sum, double code_prior) {
  if (!(evidence > 0) || !(code_prior > 0) || !std::isfinite(keys_sum)) return score;
  const double picked = std::log(evidence / code_prior) + keys_sum;
  if (!std::isfinite(score)) return picked;
  return std::max(score, picked) + std::log1p(std::exp(-std::fabs(score - picked)));
}

}  // namespace cyime
