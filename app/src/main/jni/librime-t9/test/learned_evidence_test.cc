// What a learned word weighs (learned_evidence.h), and that the Rime patch and the sentence scorers use it.
// 2026-12-14 P0: with a real user dictionary the first choice of 650 chat sentences fell from 544 to 507 on 26 keys.
#include <gtest/gtest.h>
#include <cmath>
#include <fstream>
#include <limits>
#include <sstream>
#include <string>
#include "learned_evidence.h"

using cyime::LearnedBonus;
using cyime::LearnedCodeWeight;
using cyime::LearnedKeysScore;
using cyime::LearnedTextBonus;
using cyime::LearnedWeight;

namespace {
// What the schemes set (SchemesTurnItOn checks the number).
const double kPrior = 3000, kCodePrior = 10;
const double kNone = -std::numeric_limits<double>::infinity();
}

// Learning adds: a learned word is never below the same dictionary word, on either scale.
TEST(LearnedEvidence, NeverBelowTheDictionaryWord) {
  for (double weight : {-0.34, -2.07, -5.0, -9.0, -13.0})
    for (double evidence : {0.0, 0.01, 0.1, 1.0, 25.0, 344.0}) {
      EXPECT_GE(LearnedWeight(weight, evidence, kPrior), weight);
      EXPECT_GE(LearnedCodeWeight(weight, evidence, 0.05, kCodePrior, kPrior), LearnedWeight(weight, evidence, kPrior));
      EXPECT_GE(LearnedBonus(weight, LearnedWeight(weight, evidence, kPrior)), 0.0);
    }
  EXPECT_DOUBLE_EQ(LearnedWeight(-2.07, 0.0, kPrior), -2.07);
}

// The 12-14 report: 的 weighed -3.70 as a learned word against -0.34 in the dictionary and 是 -5.14 against -1.33.
// Hundreds of picks of a word the dictionary already finds common barely move it inside a sentence.
TEST(LearnedEvidence, CommonWordsKeepTheirDictionaryWeight) {
  const double de = LearnedWeight(-0.34, 300.0, kPrior);
  EXPECT_GE(de, -0.34);
  EXPECT_LT(LearnedBonus(-0.34, de), 0.5);
  const double shi = LearnedWeight(-1.33, 300.0, kPrior);
  EXPECT_LT(LearnedBonus(-1.33, shi), 0.5);
}

// More picks, more weight; and a rare word picked often rises more than a common one picked as often.
TEST(LearnedEvidence, GrowsWithPicks) {
  double last = LearnedWeight(-7.0, 0.0, kPrior);
  for (double evidence : {0.1, 1.0, 5.0, 25.0, 100.0}) {
    const double now = LearnedWeight(-7.0, evidence, kPrior);
    EXPECT_GT(now, last);
    last = now;
  }
  EXPECT_GT(LearnedBonus(-7.0, LearnedWeight(-7.0, 25.0, kPrior)), LearnedBonus(-2.0, LearnedWeight(-2.0, 25.0, kPrior)));
}

// His 吗/嘛 rule: picking the wrong one once and the right one once restores the order, and a few picks of one word
// do not pass a word used hundreds of times.
TEST(LearnedEvidence, SymmetricAndLongUseHolds) {
  const double sum = std::exp(-2.07) + std::exp(-5.0);
  const double ma = -2.07, ma2 = -5.0;  // 吗, 嘛
  EXPECT_GT(LearnedCodeWeight(ma, 344.0, sum, kCodePrior, kPrior), LearnedCodeWeight(ma2, 3.0, sum, kCodePrior, kPrior));
  EXPECT_GT(LearnedWeight(ma, 344.0, kPrior), LearnedWeight(ma2, 3.0, kPrior));
  // Two words the dictionary finds equally likely: one pick each leaves them equal, whichever came first.
  EXPECT_DOUBLE_EQ(LearnedCodeWeight(-6.0, 1.0, 0.01, kCodePrior, kPrior), LearnedCodeWeight(-6.0, 1.0, 0.01, kCodePrior, kPrior));
  EXPECT_GT(LearnedCodeWeight(-6.0, 2.0, 0.01, kCodePrior, kPrior), LearnedCodeWeight(-6.0, 1.0, 0.01, kCodePrior, kPrior));
}

// Among the words of the same letters a pick counts for more than inside a sentence: one pick passes a word the
// dictionary finds about as likely (同时 after 同事), not one it finds ten times as likely (指导 after 知道).
TEST(LearnedEvidence, PickOfTheLettersDecidesCloseWords) {
  const double close_first = std::log(0.0055), close_second = std::log(0.0049);
  const double close_sum = 0.0055 + 0.0049 + 0.0006;
  EXPECT_GT(LearnedCodeWeight(close_second, 1.0, close_sum, kCodePrior, kPrior), close_first);
  const double far_first = std::log(0.02), far_second = std::log(0.002);
  const double far_sum = 0.02 + 0.002 + 0.001;
  EXPECT_LT(LearnedCodeWeight(far_second, 1.0, far_sum, kCodePrior, kPrior), far_first);
  EXPECT_GT(LearnedCodeWeight(far_second, 10.0, far_sum, kCodePrior, kPrior), far_first);
}

// A word the dictionary does not have: its picks alone, and no weight at all once none is left.
TEST(LearnedEvidence, WordOutsideTheDictionary) {
  EXPECT_DOUBLE_EQ(LearnedWeight(kNone, 3.0, kPrior), std::log(3.0 / kPrior));
  EXPECT_FALSE(std::isfinite(LearnedWeight(kNone, 0.0, kPrior)));
  EXPECT_DOUBLE_EQ(LearnedBonus(kNone, LearnedWeight(kNone, 0.0, kPrior)), 0.0);
  EXPECT_GT(LearnedBonus(kNone, LearnedWeight(kNone, 3.0, kPrior)), 0.0);
  EXPECT_DOUBLE_EQ(LearnedCodeWeight(kNone, 3.0, 0.0, kCodePrior, kPrior), LearnedWeight(kNone, 3.0, kPrior));
}

// The word model scores the text, not the reading: a rare reading of a common character picked a few times (呢
// read ni) gets the small bonus of the common character, not the large one of the rare reading. Where the model knows no
// better than the dictionary the bonus is the dictionary's.
TEST(LearnedEvidence, BonusIsMeasuredFromTheTextTheModelScores) {
  const double user = 3.0 / kPrior;
  const double rare_reading = std::log(2e-6), text_in_model = std::log(3e-3);
  const double bonus = LearnedBonus(rare_reading, LearnedWeight(rare_reading, 3.0, kPrior));
  EXPECT_GT(bonus, 6.0);
  const double of_text = LearnedTextBonus(bonus, user, text_in_model);
  EXPECT_NEAR(of_text, std::log1p(user / 3e-3), 1e-9);
  EXPECT_LT(of_text, 0.3);
  EXPECT_DOUBLE_EQ(LearnedTextBonus(bonus, user, std::log(1e-7)), bonus);
  EXPECT_DOUBLE_EQ(LearnedTextBonus(bonus, user, kNone), bonus);
  EXPECT_DOUBLE_EQ(LearnedTextBonus(0.0, user, text_in_model), 0.0);
  for (double model : {-20.0, -12.0, -8.0, -4.0, -1.0}) {
    EXPECT_GE(LearnedTextBonus(bonus, user, model), 0.0);
    EXPECT_LE(LearnedTextBonus(bonus, user, model), bonus);
  }
}

// Keys that spell several readings (nine keys): a pick of a word that reads all the keys is one pick among everything
// the keys were decoded as, worth kCodePrior picks. One pick passes a line up to a tenth of the sum likelier and no
// more; picked as often, two words stand as the model had them; a line never loses by its picks.
TEST(LearnedEvidence, PickOfTheKeysCountsAmongAllTheirReadings) {
  const double first = std::log(0.40), second = std::log(0.35), third = std::log(0.25), sum = 0.0;  // ln(1)
  EXPECT_GT(LearnedKeysScore(second, 1.0, sum, kCodePrior), first);
  const double far_first = std::log(0.80), far_second = std::log(0.05), far_sum = std::log(0.80 + 0.05 + 0.15);
  EXPECT_LT(LearnedKeysScore(far_second, 1.0, far_sum, kCodePrior), far_first);
  EXPECT_LT(LearnedKeysScore(far_second, 3.0, far_sum, kCodePrior), far_first);
  EXPECT_GT(LearnedKeysScore(far_second, 10.0, far_sum, kCodePrior), far_first);
  EXPECT_GT(LearnedKeysScore(first, 2.0, sum, kCodePrior), LearnedKeysScore(second, 2.0, sum, kCodePrior));
  EXPECT_GT(LearnedKeysScore(third, 2.0, sum, kCodePrior), LearnedKeysScore(third, 1.0, sum, kCodePrior));
  EXPECT_DOUBLE_EQ(LearnedKeysScore(third, 0.0, sum, kCodePrior), third);
  EXPECT_GE(LearnedKeysScore(third, 1e-9, sum, kCodePrior), third);
  EXPECT_DOUBLE_EQ(LearnedKeysScore(kNone, 3.0, sum, kCodePrior), std::log(3.0 / kCodePrior));
}

// 2026-12-15, the nine-key patch that did not pass the engine gate: with a seed user dictionary a word picked twice
// (9426) took the first place of a word the model finds many times likelier, because a pick was worth a third of
// everything the keys or letters can be. A few picks do not pass a clearly more usual word, on the keys (nine keys)
// or among the words of the same letters (26 and 14 keys); many picks do; and picking the usual word as often brings
// it back, however many that is.
TEST(LearnedEvidence, AFewPicksDoNotPassAClearlyMoreUsualWord) {
  const double usual = 0.30, rare = 0.02, rest = 0.68;
  const double keys_sum = std::log(usual + rare + rest);
  for (double picks : {1.0, 2.0})
    EXPECT_LT(LearnedKeysScore(std::log(rare), picks, keys_sum, kCodePrior), std::log(usual)) << picks;
  EXPECT_GT(LearnedKeysScore(std::log(rare), 2.0, keys_sum, 3.0), std::log(usual)) << "a third for each pick did";
  EXPECT_GT(LearnedKeysScore(std::log(rare), 17.0, keys_sum, kCodePrior), std::log(usual));
  EXPECT_GT(LearnedKeysScore(std::log(usual), 17.0, keys_sum, kCodePrior),
            LearnedKeysScore(std::log(rare), 17.0, keys_sum, kCodePrior));
  // The same among the words of one spelling, in the dictionary's units (their sum 0.01).
  const double code_sum = 0.01;
  const double usual_weight = std::log(usual * code_sum), rare_weight = std::log(rare * code_sum);
  for (double picks : {1.0, 2.0})
    EXPECT_LT(LearnedCodeWeight(rare_weight, picks, code_sum, kCodePrior, kPrior), usual_weight) << picks;
  EXPECT_GT(LearnedCodeWeight(rare_weight, 2.0, code_sum, 3.0, kPrior), usual_weight);
  EXPECT_GT(LearnedCodeWeight(rare_weight, 17.0, code_sum, kCodePrior, kPrior), usual_weight);
  EXPECT_GT(LearnedCodeWeight(usual_weight, 17.0, code_sum, kCodePrior, kPrior),
            LearnedCodeWeight(rare_weight, 17.0, code_sum, kCodePrior, kPrior));
}

#ifdef CYIME_RIME_PATCH
namespace {
std::string ReadAll(const std::string& path) {
  std::ifstream in(path);
  std::stringstream text;
  text << in.rdbuf();
  return text.str();
}
}  // namespace

// The rule is only worth its test while Rime weighs learned words with it and gives them nothing else, in both copies
// of the patch: no place taken from a dictionary word in the sentence graph, no place before every dictionary word.
TEST(LearnedEvidence, RimePatchUsesTheRule) {
  for (const char* path : {CYIME_RIME_PATCH, CYIME_RIME_PATCH_TWIN}) {
    const std::string patch = ReadAll(path);
    ASSERT_FALSE(patch.empty()) << path;
    EXPECT_NE(patch.find("cyime::LearnedWeight("), std::string::npos) << path;
    EXPECT_NE(patch.find("cyime::LearnedCodeWeight("), std::string::npos) << path;
    EXPECT_NE(patch.find("if (join_learned) learned_words.swap(homophones);"), std::string::npos)
        << path << ": learned words are counted against the dictionary's places in the sentence graph again";
    EXPECT_NE(patch.find("if (user_exact == word_exact)"), std::string::npos)
        << path << ": learned words come before dictionary words whatever they weigh again";
  }
}

// The sentence scorers add the picks as a bonus and keep no sentence from the sentence model for a learned word.
TEST(LearnedEvidence, SentenceScorersUseTheRule) {
  const std::string jni = std::string(CYIME_RIME_PATCH).substr(0, std::string(CYIME_RIME_PATCH).rfind("/cmake/"));
  const std::string rescore = ReadAll(jni + "/cyime_rime/t9_sentence_rescore.cc");
  ASSERT_FALSE(rescore.empty());
  EXPECT_NE(rescore.find("learned_share * learned_bonus(sentence)"), std::string::npos);
  EXPECT_NE(rescore.find("(learned_out && w.commit_count > 0)"), std::string::npos);
  const std::string joint = ReadAll(jni + "/cyime_rime/t9_joint_decoder.cc");
  ASSERT_FALSE(joint.empty());
  EXPECT_NE(joint.find("o.t9_learned_evidence_share_ * cyime::LearnedTextBonus("), std::string::npos);
  EXPECT_NE(rescore.find("cyime::LearnedTextBonus("), std::string::npos);
  // Nine keys: picks of the whole input are counted among the lines of the keys, and the rule that held a word
  // picked once behind a frequent one is off with it.
  EXPECT_NE(joint.find("cyime::LearnedKeysScore(ranked.first, picks, keys_sum, o.t9_learned_code_prior_)"),
            std::string::npos);
  EXPECT_NE(joint.find("if (!evidence_of_keys && start == 0 && learned_whole.count(total)"), std::string::npos);
  EXPECT_NE(joint.find("(!evidence && part->entry->commit_count > 0)"), std::string::npos);
  // A learned word is tried where its score in a line puts it (the engine gate counts the lines built for each key).
  EXPECT_NE(joint.find("if (evidence) T9OrderLearnedForLines(end.second, o.t9_learned_evidence_share_);"),
            std::string::npos);
}

// Every Chinese pinyin scheme that learns turns the rule on (a scheme without the setting falls back to the old
// weights silently).
TEST(LearnedEvidence, SchemesTurnItOn) {
  const std::string jni = std::string(CYIME_RIME_PATCH).substr(0, std::string(CYIME_RIME_PATCH).rfind("/cmake/"));
  const std::string root = jni + "/../../../..";
  for (const char* file : {"/app/src/main/assets/rime_chinese/pinyin_14jian.schema.yaml",
                           "/app/src/main/assets/rime_chinese/double_pinyin_flypy_14jian.schema.yaml",
                           "/app/src/main/assets/rime_chinese/t9_pinyin.schema.yaml"}) {
    const std::string schema = ReadAll(root + file);
    ASSERT_FALSE(schema.empty()) << file;
    EXPECT_NE(schema.find("\n  learned_evidence_prior: "), std::string::npos) << file;
    EXPECT_NE(schema.find("\n  learned_code_prior: 10\n"), std::string::npos)
        << file << ": one pick is a tenth on every layout (learned_evidence.h)";
  }
  const std::string gradle = ReadAll(root + "/app/build-logic/tasks-chinese.gradle.kts");
  ASSERT_FALSE(gradle.empty());
  size_t count = 0;
  for (size_t at = gradle.find("learned_evidence_prior: "); at != std::string::npos;
       at = gradle.find("learned_evidence_prior: ", at + 1)) ++count;
  EXPECT_GE(count, 2u) << "26 keys and double pinyin both set t9/learned_evidence_prior";
  count = 0;
  for (size_t at = gradle.find("learned_code_prior: "); at != std::string::npos;
       at = gradle.find("learned_code_prior: ", at + 1))
    if (gradle.compare(at, 24, "learned_code_prior: 10\\n") == 0) ++count;
  EXPECT_EQ(count, 2u) << "26 keys and double pinyin: one pick is a tenth, as on the other layouts";
}
#endif
