#include "t9_sentence_rescore.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <functional>
#include <limits>
#include <set>
#include <unordered_map>
#include <vector>

#include <learned_evidence.h>
#include <rime/dict/user_dictionary.h>
#include <rime/gear/poet.h>
#include <utf8.h>
#include <rime/gear/script_translator.h>
#include <rime/gear/translator_commons.h>
#include <t9_ngram_model.h>
#include <t9_sentence_scorer.h>

namespace rime {

namespace {
// Whether the typed letters read in full syllables without any correction, the last syllable included
// (aniu reads a'niu, so the corrected 按钮 never leads 阿牛). Abbreviated or unreadable letters do not count,
// except a mixed word's syllable typed whole (bzhan for B站), which is spelled as an abbreviation.
bool TypedReadsInFull(const SyllableGraph& graph) {
  const size_t end = graph.interpreted_length;
  if (end == 0) return false;
  std::set<size_t> reached{0};
  for (const auto& from : graph.edges) {
    if (!reached.count(from.first)) continue;
    for (const auto& to : from.second)
      for (const auto& spelling : to.second)
        if (!spelling.second.is_correction &&
            (spelling.second.type <= kFuzzySpelling ||
             spelling.second.cyime_whole_mixed)) {
          reached.insert(to.first);
          break;
        }
  }
  return reached.count(end) > 0;
}

// Whether code[depth..] reads over the graph from pos to target without a fuzzy spelling (模糊音), corrections
// allowed (2026-11-29). A corrected sentence that also needs a fuzzy syllable (aoxianle: 我想了, a for w and xian
// for xiang) deviates from the letters twice, and the rules below charge it for both.
bool ReadsWithoutFuzzy(const SyllableGraph& graph, const Code& code, size_t depth, size_t pos, size_t target) {
  if (depth == code.size()) return pos == target;
  const auto from = graph.edges.find(pos);
  if (from == graph.edges.end()) return false;
  for (const auto& to : from->second) {
    if (to.first > target) continue;
    const auto spelling = to.second.find(code[depth]);
    if (spelling != to.second.end() && spelling->second.type != kFuzzySpelling &&
        ReadsWithoutFuzzy(graph, code, depth + 1, to.first, target))
      return true;
  }
  return false;
}

// The typed sentences nearest to a corrected one (2026-11-29): each run of corrected words is replaced by words the
// letters spell as typed over the same span (up to three words, the dictionary's first few over each part). One
// sentence takes the replacement of highest dictionary weight in every run; the others change one run to another
// of its replacements. The caller lets the word model choose among them. Empty when a run has no typed reading.
vector<an<Sentence>> TypedCounterparts(const T9ScriptQuery& q, const Sentence& fixed, const WordGraph* graph) {
  vector<an<Sentence>> result;
  if (!graph || !q.translator || fixed.start() != q.start) return result;
  const auto& words = fixed.components();
  const auto& lengths = fixed.word_lengths();
  if (words.empty() || lengths.size() != words.size()) return result;
  vector<size_t> at{0};
  for (size_t length : lengths) at.push_back(at.back() + length);
  auto typed_words = [&](size_t from, size_t to, size_t most) {
    vector<const DictEntry*> found;
    const auto a = graph->find(static_cast<int>(from));
    if (a == graph->end()) return found;
    const auto b = a->second.find(static_cast<int>(to));
    if (b == a->second.end()) return found;
    for (const auto& entry : b->second) {
      if (q.IsCorrection(entry->code, to, from)) continue;
      found.push_back(entry.get());
      if (found.size() >= most) break;
    }
    return found;
  };
  // Grammar::Evaluate without a grammar: every word of a line costs this beside its own weight.
  constexpr double kWordCost = -13.815510557964274;
  using Words = vector<std::pair<const DictEntry*, size_t>>;
  struct Option { Words words; double weight; };
  struct Run { size_t first, last; double weight; vector<Option> options; };
  // Runs of corrected words, each with the word before and after it: a typed word may cross the corrected word's
  // edge (woxiawumaibei: 去买杯 for wumaibei corrects wu to qu, and 下午 spans the word before it, 我下).
  vector<std::pair<size_t, size_t>> spans;
  for (size_t i = 0; i < words.size(); ++i) {
    if (!q.IsCorrection(words[i].code, at[i + 1], at[i])) continue;
    const size_t first = i > 0 ? i - 1 : i, last = std::min(words.size(), i + 2);
    if (!spans.empty() && first <= spans.back().second) spans.back().second = std::max(spans.back().second, last);
    else spans.emplace_back(first, last);
  }
  vector<Run> runs;
  for (const auto& span : spans) {
    Run run{span.first, span.second, 0, {}};
    for (size_t k = run.first; k < run.last; ++k) run.weight += words[k].weight + kWordCost;
    const size_t from = at[run.first], to = at[run.last];
    // Paths of up to five typed words from `from` to `to`.
    std::function<void(size_t, Words&, double)> walk = [&](size_t pos, Words& path, double weight) {
      if (pos == to) { run.options.push_back({path, weight}); return; }
      if (path.size() == 5 || run.options.size() >= 64) return;
      const auto a = graph->find(static_cast<int>(pos));
      if (a == graph->end()) return;
      for (const auto& next : a->second) {
        if (static_cast<size_t>(next.first) > to) break;
        for (const DictEntry* entry : typed_words(pos, next.first, path.empty() && next.first == static_cast<int>(to) ? 4 : 2)) {
          path.emplace_back(entry, next.first);
          walk(next.first, path, weight + entry->weight + kWordCost);
          path.pop_back();
        }
      }
    };
    Words path;
    walk(from, path, 0);
    if (run.options.empty()) continue;
    std::stable_sort(run.options.begin(), run.options.end(),
                     [](const Option& x, const Option& y) { return x.weight > y.weight; });
    if (run.options.size() > 8) run.options.resize(8);
    runs.push_back(std::move(run));
  }
  auto make = [&](size_t changed_run, size_t option) {
    auto sentence = New<Sentence>(q.translator->language());
    double weight = fixed.weight();
    for (size_t r = 0; r < runs.size(); ++r)
      weight += runs[r].options[r == changed_run ? option : 0].weight - runs[r].weight;
    size_t r = 0;
    for (size_t i = 0; i < words.size();) {
      if (r < runs.size() && i == runs[r].first) {
        for (const auto& word : runs[r].options[r == changed_run ? option : 0].words)
          sentence->Extend(*word.first, word.second, weight);
        i = runs[r].last;
        ++r;
        continue;
      }
      sentence->Extend(words[i], at[i + 1], weight);
      ++i;
    }
    sentence->Offset(q.start);
    sentence->set_syllabifier(q.syllabifier);
    sentence->set_quality(fixed.quality());
    return sentence;
  };
  if (!runs.empty()) result.push_back(make(runs.size(), 0));
  for (size_t r = 0; r < runs.size(); ++r)
    for (size_t o = 1; o < runs[r].options.size(); ++o) result.push_back(make(r, o));
  // Closest of all: only the characters of the corrected syllables change, every other character stays
  // (woxiawumaibei: 我下去买杯凉茶给你 -> 我下午买杯凉茶给你; 杯 is no word of its own in the sentence graph).
  // The syllables are found on the syllable graph as Rime marks a correction (ScriptSyllabifier::CorrectionMarks).
  struct Step { size_t from, to; bool corrected; };
  vector<Step> steps;
  const Code& code = fixed.code();
  const auto chars = [&] {
    vector<string> out;
    const string& text = fixed.text();
    for (size_t i = 0; i < text.size();) {
      const unsigned char c = static_cast<unsigned char>(text[i]);
      const size_t n = c < 0x80 ? 1 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : 4;
      out.push_back(text.substr(i, n));
      i += n;
    }
    return out;
  }();
  const size_t whole = fixed.end() - q.start;
  std::function<bool(size_t, size_t)> align = [&](size_t depth, size_t pos) -> bool {
    if (depth == code.size()) return pos == whole;
    const auto from = q.syllables.edges.find(pos);
    if (from == q.syllables.edges.end()) return false;
    for (const auto& to : from->second) {
      if (to.first > whole) continue;
      const auto spelling = to.second.find(code[depth]);
      if (spelling == to.second.end()) continue;
      steps.push_back({pos, to.first, spelling->second.is_correction});
      if (align(depth + 1, to.first)) return true;
      steps.pop_back();
    }
    return false;
  };
  if (chars.size() != code.size() || !align(0, 0)) return result;
  // Which word each syllable belongs to.
  vector<size_t> word_of;
  for (size_t w = 0; w < words.size(); ++w) word_of.insert(word_of.end(), words[w].code.size(), w);
  if (word_of.size() != steps.size()) return result;
  // Each run of corrected syllables, alone and with the syllable before and/or after it re-read as typed (下午 spans
  // the kept 下 of 我下去: 去 alone only finds 无 五 物 屋 for wu).
  struct Edit { size_t first, last; vector<Option> options; };
  vector<Edit> edits;
  auto options_over = [&](size_t from, size_t to) {
    vector<Option> options;
    std::function<void(size_t, Words&, double)> walk = [&](size_t pos, Words& path, double weight) {
      if (pos == to) { options.push_back({path, weight}); return; }
      if (path.size() == 3 || options.size() >= 24) return;
      const auto a = graph->find(static_cast<int>(pos));
      if (a == graph->end()) return;
      for (const auto& next : a->second) {
        if (static_cast<size_t>(next.first) > to) break;
        for (const DictEntry* entry : typed_words(pos, next.first, 4)) {
          path.emplace_back(entry, next.first);
          walk(next.first, path, weight + entry->weight + kWordCost);
          path.pop_back();
        }
      }
    };
    Words path;
    walk(from, path, 0);
    std::stable_sort(options.begin(), options.end(), [](const Option& x, const Option& y) { return x.weight > y.weight; });
    if (options.size() > 4) options.resize(4);
    return options;
  };
  vector<std::pair<size_t, size_t>> bare;
  for (size_t i = 0; i < steps.size();) {
    if (!steps[i].corrected) { ++i; continue; }
    size_t j = i;
    while (j < steps.size() && steps[j].corrected) ++j;
    bare.emplace_back(i, j);
    i = j;
  }
  for (size_t b = 0; b < bare.size(); ++b) {
    const size_t lo = b > 0 ? bare[b - 1].second : 0, hi = b + 1 < bare.size() ? bare[b + 1].first : steps.size();
    for (int grow = 0; grow < 4; ++grow) {
      const size_t first = bare[b].first - ((grow & 1) && bare[b].first > lo ? 1 : 0);
      const size_t last = bare[b].second + ((grow & 2) && bare[b].second < hi ? 1 : 0);
      if (grow && first == bare[b].first && last == bare[b].second) continue;
      Edit edit{first, last, options_over(steps[first].from, steps[last - 1].to)};
      if (!edit.options.empty()) edits.push_back(std::move(edit));
    }
  }
  if (edits.empty()) return result;
  // The kept characters of a word go in as they were: the whole word with its own entry, a part of it with the
  // typed entry of those characters over the same letters when the graph has one, else the word's weight.
  auto kept_piece = [&](size_t first, size_t last) {
    auto entry = New<DictEntry>();
    const size_t w = word_of[first];
    for (size_t k = first; k < last; ++k) { entry->text += chars[k]; entry->code.push_back(code[k]); }
    entry->weight = words[w].weight;
    for (const DictEntry* typed : typed_words(steps[first].from, steps[last - 1].to, 16))
      if (typed->text == entry->text) { entry->weight = typed->weight; break; }
    return entry;
  };
  vector<an<DictEntry>> owned;
  // One sentence for each option of each edit; the other runs take their own first edit's first option.
  vector<size_t> base_of(bare.size(), edits.size());
  for (size_t e = 0; e < edits.size(); ++e)
    for (size_t b = 0; b < bare.size(); ++b)
      if (base_of[b] == edits.size() && edits[e].first == bare[b].first && edits[e].last == bare[b].second) base_of[b] = e;
  auto make_edit = [&](size_t changed, size_t option) -> an<Sentence> {
    vector<std::pair<size_t, size_t>> chosen;  // (edit, option), ordered by position
    for (size_t b = 0; b < bare.size(); ++b) {
      if (edits[changed].first <= bare[b].first && bare[b].second <= edits[changed].last) {
        if (chosen.empty() || chosen.back().first != changed) chosen.emplace_back(changed, option);
        continue;
      }
      if (base_of[b] == edits.size()) return nullptr;
      chosen.emplace_back(base_of[b], 0);
    }
    for (size_t k = 1; k < chosen.size(); ++k)
      if (edits[chosen[k].first].first < edits[chosen[k - 1].first].last) return nullptr;
    auto sentence = New<Sentence>(q.translator->language());
    vector<std::pair<const DictEntry*, size_t>> pieces;
    size_t c = 0;
    for (size_t i = 0; i < steps.size();) {
      if (c < chosen.size() && i == edits[chosen[c].first].first) {
        for (const auto& word : edits[chosen[c].first].options[chosen[c].second].words) pieces.push_back(word);
        i = edits[chosen[c].first].last;
        ++c;
        continue;
      }
      // A run of kept syllables within one word, up to the next edit.
      const size_t stop = c < chosen.size() ? edits[chosen[c].first].first : steps.size();
      size_t j = i;
      while (j < stop && word_of[j] == word_of[i]) ++j;
      const size_t w = word_of[i];
      const bool whole_word = (i == 0 || word_of[i - 1] != w) && (j == steps.size() || word_of[j] != w);
      if (whole_word) {
        pieces.emplace_back(&words[w], steps[j - 1].to);
      } else {
        owned.push_back(kept_piece(i, j));
        pieces.emplace_back(owned.back().get(), steps[j - 1].to);
      }
      i = j;
    }
    double weight = 0;
    for (const auto& piece : pieces) weight += piece.first->weight + kWordCost;
    for (const auto& piece : pieces) sentence->Extend(*piece.first, piece.second, weight);
    sentence->Offset(q.start);
    sentence->set_syllabifier(q.syllabifier);
    sentence->set_quality(fixed.quality());
    return sentence;
  };
  for (size_t e = 0; e < edits.size(); ++e)
    for (size_t o = 0; o < edits[e].options.size(); ++o)
      if (auto sentence = make_edit(e, o)) result.push_back(sentence);
  return result;
}

// Whether the sentence's only corrections lie in its last word and that word spans at least three letters
// (nihso: 你好 through hso -> hao; jintisn: 今天; xiexir: 谢谢). A one- or two-letter tail is still being typed
// and a correction there only makes particles (henhaok -> 很好哦), so it never counts.
bool CorrectedOnlyAtTail(const T9ScriptQuery& q, const Sentence& sentence) {
  const auto& words = sentence.components();
  const auto& lengths = sentence.word_lengths();
  if (words.empty() || lengths.size() != words.size()) return false;
  const size_t end = sentence.end() - q.start;
  const size_t last_length = lengths.back();
  if (last_length < 3 || last_length > end) return false;
  const size_t last_start = end - last_length;
  if (!q.IsCorrection(words.back().code, end, last_start)) return false;
  if (last_start == 0) return true;
  const Code& code = sentence.code();
  const size_t last_syllables = words.back().code.size();
  if (last_syllables > code.size()) return false;
  Code prefix;
  prefix.assign(code.begin(), code.end() - static_cast<std::ptrdiff_t>(last_syllables));
  return !q.IsCorrection(prefix, last_start);
}
}  // namespace

bool T9InitialsOnly(const string& input) {
  if (input.size() < 2) return false;
  for (char ch : input)
    if (ch < 'a' || ch > 'z' || std::strchr("aeiouv", ch)) return false;
  return true;
}

void T9RescoreSentences(const T9ScriptQuery& q, const T9NgramModel* ngram, bool ngram_sentence_start,
                        size_t keys_per_syllable, double rime_weight, double tail_correction_margin,
                        double slip_margin, int initials_choices, double initials_margin,
                        const string& initials_first, double near_penalty, Poet* poet,
                        const WordGraph* sentence_graph, int max_sentences, double cutoff,
                        const an<Sentence>& exact_sentence, const an<Sentence>& rime_best,
                        deque<an<Sentence>>* sentences, bool slip_only,
                        vector<std::pair<double, an<Sentence>>>* runners_up,
                        const deque<an<Sentence>>* built, double built_rime_weight, bool* stray_decided,
                        const vector<int>* built_fuzzy, double fuzzy_penalty,
                        const string& left_context, double context_weight,
                        const T9KvRescoreOptions* kv_opts, double eos_weight) {
  // translator/max_sentences gave the n-best to choose from; the menu keeps one sentence, as with
  // max_sentences: 1 (followed by Rime's best when that one is a correction).
  auto corrected = [&](const an<Sentence>& sentence) {
    return q.enable_correction && q.IsCorrection(sentence->code(), sentence->end() - q.start);
  };
  an<Sentence> chosen = sentences->front();
  auto needs_fuzzy = [&](const an<Sentence>& sentence) {
    return !ReadsWithoutFuzzy(q.syllables, sentence->code(), 0, sentence->start() - q.start, sentence->end() - q.start);
  };
  // The best sentence read through a fuzzy spelling when a typed one was chosen instead (see below).
  an<Sentence> fuzzy_choice;
  double fuzzy_score = -std::numeric_limits<double>::infinity();
  // The best corrected sentence when none leads (see the slip rule below); it follows the typed choice.
  an<Sentence> kept_fix;
  if (runners_up) {
    runners_up->clear();
    for (const auto& sentence : *sentences)
      if (!corrected(sentence)) runners_up->emplace_back(sentences->front()->weight() - sentence->weight(), sentence);
  }
  const string& in = q.input;
  size_t groups = 0;
  bool vowel = false, consonants_only = !in.empty();
  for (char ch : in) {
    // 14-key merged keys are capitals; E/U/O/A carry the vowels (er, ui, op, as).
    const bool v = ch && std::strchr("aeiouvEUOA", ch);
    if (v && !vowel) ++groups;
    vowel = v;
    if (ch < 'a' || ch > 'z' || v) consonants_only = false;
  }
  if (keys_per_syllable) {
    // Double pinyin: every key pair is a whole syllable (tkgjxp is ting gan xie), and the vowels sit on
    // any key, so 挺感谢 never reached the word model. Syllables are counted by keys instead.
    const size_t keys = static_cast<size_t>(std::count_if(in.begin(), in.end(), [](char ch) { return ch != '\''; }));
    groups = keys / keys_per_syllable;
    consonants_only = false;
  }
  // Initials and short abbreviations (zjqa, zdky) keep Rime's dictionary order, unless t9/initials_choices asks for
  // the computed score there too.
  const bool initials = consonants_only && !keys_per_syllable && initials_choices > 0 && T9InitialsOnly(in);
  if (ngram && (initials || (!consonants_only && groups >= 2))) {
    // Substring -> model word id, kept across keys (consecutive n-bests share most substrings).
    thread_local std::unordered_map<string, int32_t> ids;
    thread_local const T9NgramModel* ids_model = nullptr;
    if (ids_model != ngram || ids.size() > 65536) { ids.clear(); ids_model = ngram; }
    auto word_id = [&](const string& word) {
      auto found = ids.find(word);
      if (found != ids.end()) return found->second;
      const int32_t id = ngram->Id(word);
      ids.emplace(word, id);
      return id;
    };
    // ln P(text): summed over its splits into model words (words up to 8 characters) under the
    // bigram/trigram chain, so 被嫌弃了 and 被掀起了 compare as text whatever words Rime used; plus the
    // sentence-position rules Rime applied while making it (吧 not first, 被 not last). A small beam of
    // last-word states per position carries the chain. A single unigram-chosen split read 他也会来的 as
    // 他也|会|来|的 (-26.4) against 他也|回来|的 (-25.4); its best split 他|也会|来|的 (-20.75) still trails
    // 他也|回来的 (-20.69), but the text's other readings add up (-20.56 against -20.67).
    // Committed text before the composition ("\x1e" + text from the app, as for nine keys; absent = unknown): its last
    // two model words are the history of the first word, as in the joint decoder (T9DecodeJoint). Nothing or a non-Han
    // character right before the composition is a sentence start. Used only with t9/context_weight > 0: the score is
    // then the score without context moved that share of the way towards the score with it, so the context only
    // decides between sentences the model already finds about as likely.
    bool context_known = false;
    int32_t context_prev2 = ::T9NgramModel::kUnseen, context_prev1 = ::T9NgramModel::kUnseen;
    if (context_weight > 0 && !left_context.empty() && left_context[0] == '\x1e') {
      const string history = left_context.substr(1);
      auto run = history.end();
      size_t chars = 0;
      bool bounded = false;
      while (chars < 16 && run != history.begin()) {
        auto at = run;
        const uint32_t c = utf8::unchecked::prior(at);
        if (!((c >= 0x3400 && c <= 0x4DBF) || (c >= 0x4E00 && c <= 0x9FFF) || c == 0x3007)) { bounded = true; break; }
        run = at;
        ++chars;
      }
      if (!chars) {
        context_prev1 = ngram->Bos();
      } else {
        vector<int32_t> parts;
        ngram->Decompose(string(run, history.end()), &parts);
        context_prev1 = parts.back();
        context_prev2 = parts.size() >= 2 ? parts[parts.size() - 2] : bounded ? ngram->Bos() : ::T9NgramModel::kUnseen;
        if (context_prev1 == ::T9NgramModel::kUnseen) context_prev2 = ::T9NgramModel::kUnseen;
      }
      context_known = true;
    }
    auto score_text = [&](const Sentence& sentence, bool with_context) {
      const string& text = sentence.text();
      vector<size_t> at{0};
      for (size_t i = 0; i < text.size();) {
        const unsigned char c = static_cast<unsigned char>(text[i]);
        i += c < 0x80 ? 1 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : 4;
        at.push_back(std::min(i, text.size()));
      }
      const size_t n = at.size() - 1;
      // The word model has no Latin letters, so a mixed word (B站, C盘, AI) would be scored as an unseen
      // letter and the sentence lose to any Han reading (不站上面的视频). Such a word is scored once whole, by
      // its dictionary weight (ln of its frequency, as Rime weighs it) brought to the model's scale, besides the
      // splits of its text. The two scales differ by about this much: over the 305,851 base.dict words (weight
      // ≥ 20) the model has, ln P(word) − Rime's ln(weight / 1e8) has median −3.75 (p25 −4.67, p75 −2.41).
      // That is a word's frequency alone; the Han words around it are scored after the words before them, which
      // in chat raises a word by about kInContext over its frequency (ln P(word | the two words before) − ln P(word)
      // over the fixture chat texts and sentences, 393 words: median 2.10, mean 2.25). Without it a mixed word lost
      // to readings the model knows only as pieces (我上班站看了 over 我上B站看了, 帮我拍一下这张图 over 帮我P一下这张图).
      constexpr double kInContext = 2.1;
      constexpr double kDictionaryToModel = -3.75 + kInContext;
      struct Whole { size_t start, end; double weight; };
      vector<Whole> wholes;
      {
        size_t byte = 0;
        for (const auto& word : sentence.components()) {
          const size_t from = byte;
          byte += word.text.size();
          const bool has_latin = std::any_of(word.text.begin(), word.text.end(),
                                             [](char ch) { return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z'); });
          const auto first = std::lower_bound(at.begin(), at.end(), from);
          const auto last = std::lower_bound(at.begin(), at.end(), byte);
          if (first == at.end() || last == at.end() || *first != from || *last != byte) continue;
          const size_t char_start = static_cast<size_t>(first - at.begin());
          const size_t char_end = static_cast<size_t>(last - at.begin());
          if (!has_latin) {
            if (char_end - char_start < 2 || word_id(word.text) != ::T9NgramModel::kUnseen) continue;
            if (word.commit_count <= 0 && word.weight < -13.5) continue;
          }
          wholes.push_back({char_start, char_end, word.weight + kDictionaryToModel});
        }
      }
      struct State { double value; int32_t prev2, prev1; bool started; };
      constexpr size_t kStates = 4;
      auto log_add = [](double a, double b) {
        if (!std::isfinite(a)) return b;
        if (!std::isfinite(b)) return a;
        return std::max(a, b) + std::log1p(std::exp(-std::fabs(a - b)));
      };
      const int32_t root = ngram_sentence_start ? ngram->Bos() : ::T9NgramModel::kUnseen;
      // The states after a character depend only on the text up to it (and on the model and the start rule),
      // and the sentences of one n-best, and of the next key's, mostly begin alike. They are kept by prefix and
      // a sentence starts from its longest prefix kept: the same states and the same sum, without working them
      // out again for every sentence. A sentence with a mixed word scored whole is worked out on its own.
      thread_local std::unordered_map<string, vector<State>> kept;
      thread_local const T9NgramModel* kept_model = nullptr;
      thread_local bool kept_start = false;
      if (kept_model != ngram || kept_start != ngram_sentence_start || kept.size() > 2048) {
        kept.clear();
        kept_model = ngram;
        kept_start = ngram_sentence_start;
      }
      // Scores after a context are not kept by prefix (the kept states assume no history).
      const bool keep = wholes.empty() && !with_context;
      vector<vector<State>> states(n + 1);
      if (with_context) states[0].push_back({0, context_prev2, context_prev1, true});
      else states[0].push_back({0, root, root, false});
      size_t first = 1;
      string prefix;
      for (; keep && first <= n; ++first) {
        prefix.assign(text, 0, at[first]);
        const auto known = kept.find(prefix);
        if (known == kept.end()) break;
        states[first] = known->second;
      }
      for (size_t end = first; end <= n; ++end) {
        auto& here = states[end];
        for (size_t start = end > 8 ? end - 8 : 0; start < end; ++start) {
          if (states[start].empty()) continue;
          const int32_t id = word_id(text.substr(at[start], at[end] - at[start]));
          const auto whole = id == ::T9NgramModel::kUnseen
              ? std::find_if(wholes.begin(), wholes.end(), [&](const Whole& w) { return w.start == start && w.end == end; })
              : wholes.end();
          if (id == ::T9NgramModel::kUnseen && end - start > 1 && whole == wholes.end()) continue;
          for (const State& from : states[start]) {
            const double value = from.value + (whole != wholes.end() ? whole->weight : from.started
                ? ngram->LogProb3(from.prev2, from.prev1, id) : ngram->Start(id, ngram_sentence_start));
            const State next{value, from.started ? from.prev1 : root, id, true};
            // One state per last word (it decides the next transition), the best kStates kept.
            auto same = std::find_if(here.begin(), here.end(), [&](const State& s) { return s.prev1 == id; });
            if (same != here.end()) {
              const double sum = log_add(same->value, value);
              if (value > same->value) *same = next;
              same->value = sum;
              continue;
            }
            if (here.size() < kStates) { here.push_back(next); continue; }
            auto worst = std::min_element(here.begin(), here.end(),
                                          [](const State& a, const State& b) { return a.value < b.value; });
            if (value > worst->value) *worst = next;
          }
        }
        if (keep) {
          prefix.assign(text, 0, at[end]);
          kept.emplace(prefix, here);
        }
      }
      double total = -std::numeric_limits<double>::infinity();
      for (const State& s : states[n])
        total = log_add(total, s.value + (eos_weight > 0 && s.started
                                              ? eos_weight * ngram->LogProb3(s.prev2, s.prev1, ngram->Eos()) : 0.0));
      const auto& words = sentence.components();
      if (!words.empty() && poet) {
        total += poet->PositionAdjust(words.front().text, true, words.size() == 1);
        if (words.size() > 1) total += poet->PositionAdjust(words.back().text, false, true);
      }
      return total;
    };
    auto score = [&](const Sentence& sentence) {
      const double plain = score_text(sentence, false);
      // Initials only (yggd 有关规定) keep their own order: after a sentence start the context put 一个个都 first.
      if (!context_known || initials) return plain;
      return plain + context_weight * (score_text(sentence, true) - plain);
    };
    if (initials) {
      // Initials only (2026-11-13): whole dictionary words and sentences made of words are ordered by the same
      // computed score as full input, so a common combination (wmjs 我们就是, xydj 需要多久) leads a rarer dictionary
      // word (文明建设, 需要大家) by its frequency and nothing else. The translator added the leading whole words as
      // one-word sentences. Corrected readings stay out, as for full input.
      deque<an<Sentence>> pool;
      std::set<string> seen;
      for (const auto& sentence : *sentences)
        if (!corrected(sentence) && seen.insert(sentence->text()).second) pool.push_back(sentence);
      vector<std::pair<double, an<Sentence>>> ranked;
      for (const auto& sentence : pool)
        ranked.emplace_back(score(*sentence) + rime_weight * sentence->weight(), sentence);
      if (ranked.empty()) { sentences->clear(); sentences->push_back(chosen); return; }
      // The first choice of the old order (the dictionary's first word, or Rime's first sentence when no word has
      // these initials) keeps its place unless another candidate's score is higher by the margin: near a tie the
      // dictionary count and the word model disagree both ways (jyb 进一步 / 加油吧), and a word that was right
      // must not move for that.
      const string kept = initials_first.empty() ? ranked.front().second->text() : initials_first;
      std::stable_sort(ranked.begin(), ranked.end(), [](const auto& a, const auto& b) { return a.first > b.first; });
      if (initials_margin > 0 && ranked.front().second->text() != kept) {
        const auto first = std::find_if(ranked.begin(), ranked.end(),
                                        [&](const auto& item) { return item.second->text() == kept; });
        if (first != ranked.end() && ranked.front().first - first->first < initials_margin)
          std::rotate(ranked.begin(), first, first + 1);
      }
      sentences->clear();
      for (const auto& item : ranked) {
        if (sentences->size() >= static_cast<size_t>(initials_choices)) break;
        sentences->push_back(item.second);
      }
      return;
    }
    // A typo correction never wins on the word model alone. Corrected sentences would also take
    // n-best places from typed readings (qunawanle lost 你去哪玩了 to 你去哪完了 once swapped letters
    // were corrections), so the choice is among sentences made from the same graph without
    // corrected words: the typed n-best, made again when corrections left two typed sentences or
    // fewer (rebuilding whenever one place was taken cost a per-key p95 of +3.5%, this +1.6%).
    // A sentence pays `near_penalty` for each word that is only the second dictionary word of its letters
    // (translator/sentence_near_homophone_margin lets those into the sentence graph: 充了 beside 冲了, 我妈 beside
    // 我吗). The dictionary's first word keeps its place unless the word model prefers the other by more than that.
    auto near_words = [](const Sentence& sentence) {
      const auto& words = sentence.components();
      return std::count_if(words.begin(), words.end(), [](const DictEntry& word) { return word.near_homophone; });
    };
    // CyIME (learned_evidence.h): a learned word's picks raised its dictionary weight by evidence_bonus. The word
    // model scores the text by its own estimate and knows nothing of the picks, so a share of the bonus is added for
    // every learned word the model has (t9/learned_evidence_share; a word the model lacks is scored by its dictionary
    // weight above, picks included). That is all a learned word gets in the choice of the sentence. The model scores
    // the text whatever its reading, so the bonus is measured from the likelier of the dictionary's weight for this
    // reading and the model's own ln P of the text (LearnedTextBonus).
    const double learned_share = q.translator ? q.translator->learned_evidence_share() : 0.0;
    const double learned_prior = q.translator && q.translator->user_dict()
        ? q.translator->user_dict()->evidence_prior() : 0.0;
    auto learned_bonus = [&](const Sentence& sentence) {
      double bonus = 0;
      if (learned_share > 0 && learned_prior > 0)
        for (const auto& word : sentence.components()) {
          if (!(word.evidence_bonus > 0)) continue;
          const int32_t id = word_id(word.text);
          if (id == ::T9NgramModel::kUnseen) continue;
          bonus += cyime::LearnedTextBonus(word.evidence_bonus, word.evidence / learned_prior,
                                           ngram->LogProb(::T9NgramModel::kUnseen, id));
        }
      return bonus;
    };
    auto total = [&](const Sentence& sentence) {
      return score(sentence) + rime_weight * sentence.weight() - near_penalty * near_words(sentence) +
             learned_share * learned_bonus(sentence);
    };
    deque<an<Sentence>> pool;
    for (const auto& sentence : *sentences)
      if (!corrected(sentence)) pool.push_back(sentence);
    // Sentences through a second dictionary word come on top of the n-best, so they do not count here.
    const auto typed = std::count_if(pool.begin(), pool.end(), [&](const auto& s) { return !near_words(*s); });
    if (typed <= 2 && pool.size() < sentences->size() && sentence_graph && poet) {
      // Spans holding no corrected syllable keep all their words without looking at each one.
      vector<std::pair<size_t, size_t>> corrected_edges;
      for (const auto& from : q.syllables.edges)
        for (const auto& to : from.second)
          for (const auto& spelling : to.second)
            if (spelling.second.is_correction) { corrected_edges.emplace_back(from.first, to.first); break; }
      WordGraph typed;
      for (const auto& from : *sentence_graph)
        for (const auto& to : from.second) {
          const bool clean = std::none_of(corrected_edges.begin(), corrected_edges.end(), [&](const auto& edge) {
            return edge.first >= from.first && edge.second <= to.first;
          });
          auto& bucket = typed[from.first][to.first];
          if (clean) { bucket = to.second; continue; }
          for (const auto& entry : to.second)
            if (!q.IsCorrection(entry->code, to.first, from.first)) bucket.push_back(entry);
        }
      auto remade = poet->MakeSentences(typed, q.syllables.interpreted_length,
                                        q.translator->GetPrecedingText(q.start), max_sentences, cutoff);
      for (auto& sentence : remade) {
        sentence->Offset(q.start);
        sentence->set_syllabifier(q.syllabifier);
      }
      if (exact_sentence && !corrected(exact_sentence)) remade.push_front(exact_sentence);
      if (!remade.empty()) pool = std::move(remade);
    }
    double chosen_score = -std::numeric_limits<double>::infinity();
    // The typed choice is made without the sentences through a second dictionary word, and the corrections below
    // are judged against it as before; the best of those sentences takes the first place only at the end, when
    // no correction did and its score, penalty paid, is still the higher one.
    an<Sentence> near_choice;
    double near_score = -std::numeric_limits<double>::infinity();
    vector<std::pair<double, an<Sentence>>> ranked;
    // 2026-11-29: a sentence read through a fuzzy spelling (模糊音) is chosen only when no sentence reads the letters as
    // typed; otherwise the typed choice leads and the best fuzzy one follows it when it scored higher
    // (xianglingyun: 向凌云, then 像林允). A person who typed the letters right gets what they typed first.
    const bool plain = std::any_of(pool.begin(), pool.end(), [](const auto& s) { return !s->fuzzy_spelling(); });
    for (const auto& sentence : pool) {
      const double value = total(*sentence);
      if (runners_up) ranked.emplace_back(value, sentence);
      if (plain && sentence->fuzzy_spelling()) {
        if (value > fuzzy_score) { fuzzy_score = value; fuzzy_choice = sentence; }
        continue;
      }
      if (near_words(*sentence)) {
        if (value > near_score) { near_score = value; near_choice = sentence; }
        continue;
      }
      if (value > chosen_score) { chosen_score = value; chosen = sentence; }
    }
    // `built` (t9/model_sentences): whole sentences the caller built with the word model. They are not made from
    // this graph, so they stand beside the pool as the sentences through a second dictionary word do: each word the
    // caller marked pays `near_penalty`, and the best one leads only at the end, the typed choice after it.
    // `built_rime_weight` weighs Rime's own sentence weights into this comparison alone (the typed choice above is
    // made without it).
    // A sentence through a second dictionary word that led while keys arrived (it beats the typed choice) and loses
    // the first place to a built one follows it, before the typed choice: what was first before the pause stays in
    // the menu, second. Not when the built one (or the typed choice) is the same text in other words.
    an<Sentence> near_led;
    // `built_fuzzy` (beside `built`, t9/model_sentences_fuzzy_penalty): how many syllables of each built sentence are
    // read only through a fuzzy spelling (模糊音); each costs `fuzzy_penalty`. Such a sentence guesses that the letters
    // were spelt with an accent: when one leads, the sentence that leads without them (what the comparison chose before
    // they joined) follows it, so a sentence typed right stays in the menu.
    an<Sentence> typed_led;
    if (built) {
      if (near_choice && near_score > chosen_score) near_led = near_choice;
      an<Sentence> typed_choice = near_choice;
      double typed_score = near_score;
      for (size_t i = 0; i < built->size(); ++i) {
        const auto& sentence = (*built)[i];
        const int fuzzy = built_fuzzy && i < built_fuzzy->size() ? (*built_fuzzy)[i] : 0;
        const double value = total(*sentence) + built_rime_weight * (sentence->weight() - chosen->weight()) -
                             fuzzy * fuzzy_penalty;
        if (runners_up) ranked.emplace_back(value, sentence);
        // 2026-11-29: a built sentence read through a fuzzy spelling does not lead either when a sentence reads the
        // letters as typed; it may follow the typed choice, as the fuzzy ones of the pool do (biedianwoha: 别点我发
        // through h/f led).
        if (fuzzy && plain) {
          if (value > fuzzy_score) { fuzzy_score = value; fuzzy_choice = sentence; }
          continue;
        }
        if (value > near_score) { near_score = value; near_choice = sentence; }
        if (!fuzzy && value > typed_score) { typed_score = value; typed_choice = sentence; }
      }
      if (typed_choice && typed_choice != near_choice && typed_score > chosen_score &&
          typed_choice->text() != near_choice->text() && typed_choice->text() != chosen->text())
        typed_led = typed_choice;
      if (near_led && (near_led == near_choice || near_led->text() == near_choice->text() ||
                       near_led->text() == chosen->text() || (typed_led && near_led->text() == typed_led->text())))
        near_led.reset();
    }
    // All-layout post-pause Neural KV Reranking over clean, exact-typed whole sentences (pool + built).
    // Preserves user-learned entries (commit_count > 0) and never lets fuzzy or typo-corrected readings jump exact ones.
    if (T9RefiningSentences() && kv_opts && !kv_opts->model.empty() && T9UsesKvScorer(kv_opts->model)) {
      const an<Sentence> incumbent = (near_choice && near_score > chosen_score) ? near_choice : chosen;
      const double incumbent_score = (near_choice && near_score > chosen_score) ? near_score : chosen_score;
      auto kv_ok = [&](const an<Sentence>& s) {
        if (!s || s->fuzzy_spelling()) return false;
        const auto nchars = utf8::distance(s->text().begin(), s->text().end());
        const int min_c = std::max(4, kv_opts->min_syllables);
        if (nchars < min_c || nchars > 36) return false;
        if (nchars == 4 && s->components().size() < 2) return false;
        // A sentence with a learned word was kept from the sentence model ("preserves user-learned entries"): with
        // his dictionary that was 106 of 545 sentences the model could have corrected, and most of the 37 first
        // choices lost. With t9/learned_evidence_prior the picks are in the score the model's gain is added to.
        const bool learned_out = !(q.translator && q.translator->learned_evidence());
        return std::none_of(s->components().begin(), s->components().end(), [&](const DictEntry& w) {
          return (learned_out && w.commit_count > 0) || w.IsPredictiveMatch();
        });
      };
      if (kv_ok(incumbent) && std::isfinite(incumbent_score)) {
        struct Cand { double eng_score; an<Sentence> sent; bool from_near; };
        vector<Cand> cands;
        std::set<string> seen_txt;
        cands.push_back({incumbent_score, incumbent, incumbent == near_choice});
        seen_txt.insert(incumbent->text());

        vector<Cand> others;
        for (const auto& s : pool) {
          if (plain && s->fuzzy_spelling()) continue;
          if (!kv_ok(s) || !seen_txt.insert(s->text()).second) continue;
          others.push_back({total(*s), s, near_words(*s) > 0});
        }
        if (built) {
          for (size_t i = 0; i < built->size(); ++i) {
            const int fz = (built_fuzzy && i < built_fuzzy->size()) ? (*built_fuzzy)[i] : 0;
            if (fz && plain) continue;
            const auto& s = (*built)[i];
            if (!kv_ok(s) || !seen_txt.insert(s->text()).second) continue;
            const double val = total(*s) + built_rime_weight * (s->weight() - chosen->weight()) - fz * fuzzy_penalty;
            others.push_back({val, s, true});
          }
        }
        std::stable_sort(others.begin(), others.end(), [](const Cand& a, const Cand& b) {
          return a.eng_score > b.eng_score;
        });
        const size_t cap = static_cast<size_t>(std::max(2, std::min(28, kv_opts->max_candidates)));
        for (size_t i = 0; i < others.size() && cands.size() < cap; ++i) {
          cands.push_back(std::move(others[i]));
        }
        if (cands.size() >= 2) {
          vector<string> texts;
          texts.reserve(cands.size());
          for (const auto& c : cands) texts.push_back(c.sent->text());
          vector<double> neural;
          const string kv_ctx = kv_opts->use_context ? left_context : string();
          if (T9ScoreSentencesSync(kv_opts->model, kv_ctx, texts, &neural) &&
              neural.size() == cands.size() && std::isfinite(neural[0])) {
            size_t win = 0;
            double best_gain = kv_opts->margin;
            for (size_t j = 1; j < cands.size(); ++j) {
              if (!std::isfinite(neural[j])) continue;
              const double gain = (cands[j].eng_score - cands[0].eng_score) +
                                  kv_opts->weight * (neural[j] - neural[0]);
              if (gain > best_gain) { best_gain = gain; win = j; }
            }
            if (win > 0) {
              // Promote KV winner into near_choice slot so existing incumbent remains runner-up behind it!
              near_choice = cands[win].sent;
              near_score = chosen_score + best_gain + 1e-3;
              if (incumbent != chosen && incumbent->text() != near_choice->text() && incumbent->text() != chosen->text()) {
                near_led = incumbent;
              }
            }
            if (runners_up) {
              for (auto& rk : ranked) {
                for (size_t j = 0; j < cands.size(); ++j) {
                  if (std::isfinite(neural[j]) && rk.second->text() == cands[j].sent->text()) {
                    rk.first = cands[j].eng_score + kv_opts->weight * (neural[j] - neural[0]) +
                               (j == win && win > 0 ? 50.0 : 0.0);
                    break;
                  }
                }
              }
            }
          }
        }
      }
    }
    if (fuzzy_choice && !(fuzzy_score > std::max(chosen_score, near_score))) fuzzy_choice.reset();
    if (runners_up) {
      std::stable_sort(ranked.begin(), ranked.end(), [](const auto& a, const auto& b) { return a.first > b.first; });
      runners_up->clear();
      for (const auto& item : ranked) runners_up->emplace_back(ranked.front().first - item.first, item.second);
    }
    // With stray initials (Syllabifier::MarkStrayInitials) the typed reading stands only through initials weighed as
    // slips, so the corrected n-best is chosen by the word model too and leads (清晨 over 清真 in 是清晨的一杯).
    if (q.syllables.cyime_stray_initials && q.enable_correction && !slip_only) {
      // t9/extra_corrections_pay_margin: every correction after a sentence's first costs `slip_margin` here too.
      // Without it a sentence that also left out a letter pressed twice led for being a word shorter
      // (nizhdjia...butinghuaa: 不听话 over 不听话啊; burannixanle: 不然闲了 over 不然你惨了).
      const bool pay = slip_margin > 0 && q.translator && q.translator->extra_corrections_pay_margin();
      an<Sentence> fixed;
      double fixed_score = -std::numeric_limits<double>::infinity();
      for (const auto& sentence : *sentences) {
        if (!corrected(sentence)) continue;
        double value = total(*sentence);
        if (pay) {
          const string marks = sentence->correction_marks();
          value -= slip_margin * (std::max<std::ptrdiff_t>(0, std::count(marks.begin(), marks.end(), '=') - 1) +
                                  (needs_fuzzy(sentence) && !needs_fuzzy(chosen) ? 1 : 0));
        }
        if (value > fixed_score) { fixed_score = value; fixed = sentence; }
      }
      // t9/stray_correction_margin (ln units, on the scheme's own translator): the corrected sentence leads only when
      // its score beats the typed choice's by this much. A word typed by its initials inside a sentence of full pinyin
      // also leaves stray initials, and the corrected reading of them led it whatever the word model said. Unset: the
      // corrected sentence always leads, as before.
      const double margin = q.translator ? q.translator->stray_correction_margin()
                                         : -std::numeric_limits<double>::infinity();
      if (stray_decided && std::isfinite(margin)) *stray_decided = true;
      if (fixed && fixed_score > chosen_score + margin) {
        sentences->clear();
        sentences->push_back(fixed);
        sentences->push_back(chosen);
        return;
      }
    }
    // A slip in the last syllable (nihso, jintisn, xiexir, nihap): the typed letters only read as abbreviations
    // (你受, 近体是你, 歇息人), which MarkStrayInitials leaves alone because the last syllable may still be typed.
    // The corrected sentence leads when the typed letters cannot be read in full, its corrections are all in a
    // last word of three letters or more, and it beats the typed choice by `tail_correction_margin`
    // (t9/tail_correction_margin, ln units; 0 keeps the typed reading first as before). The typed choice follows.
    if (tail_correction_margin > 0 && q.enable_correction && std::isfinite(chosen_score) && !corrected(chosen) &&
        !TypedReadsInFull(q.syllables)) {
      an<Sentence> tail;
      double tail_score = -std::numeric_limits<double>::infinity();
      for (const auto& sentence : *sentences) {
        if (!corrected(sentence) || !CorrectedOnlyAtTail(q, *sentence)) continue;
        const double value = total(*sentence);
        if (value > tail_score) { tail_score = value; tail = sentence; }
      }
      if (tail && tail_score > chosen_score + tail_correction_margin) {
        sentences->clear();
        sentences->push_back(tail);
        sentences->push_back(chosen);
        return;
      }
    }
    // A slip anywhere in a sentence (2026-11-13, nichifanoema: 你吃饭哦饿吗 led 你吃饭了吗). Pinyin is dense, so the
    // letters of a slip nearly always still read as something and the typed reading kept the first place whatever it
    // said. A corrected sentence among Rime's n-best now leads when the word model finds it more likely than the
    // typed choice by `slip_margin` for every corrected syllable (t9/slip_correction_margin, ln units; 0: off).
    // The typed choice follows.
    // 2026-11-29: the correction is weighed against the typed sentence nearest to it, not only against the typed
    // choice of the n-best. The n-best is made from each span's first dictionary words, so the sentence the letters
    // spell as typed was often missing, and a correction then beat a typed choice that was nonsense (nageshunimaidaoleba:
    // 那个是你买到了吧 corrects shu to shi; the typed choice was 那个数你买倒了吧, 那个书你买到了吧 never made). Before a
    // correction leads, each of its runs of corrected words is replaced by typed words over the same letters (one
    // word or two); the best such sentence joins the typed choice, and the correction leads only if it still wins by
    // the margin. A correctly typed sentence keeps the first place and a slip is still corrected, without trading one
    // for the other.
    if (slip_margin > 0 && q.enable_correction && std::isfinite(chosen_score) && !corrected(chosen)) {
      auto slips_of = [&](const an<Sentence>& sentence) {
        const string marks = sentence->correction_marks();
        return std::max<std::ptrdiff_t>(1, std::count(marks.begin(), marks.end(), '=')) +
               (needs_fuzzy(sentence) && !needs_fuzzy(chosen) ? 1 : 0);
      };
      const bool chosen_fuzzy = needs_fuzzy(chosen);
      for (const auto& sentence : *sentences) {
        if (!corrected(sentence) || total(*sentence) - slip_margin * slips_of(sentence) <= chosen_score) continue;
        for (const auto& typed : TypedCounterparts(q, *sentence, sentence_graph)) {
          if (corrected(typed) || (!chosen_fuzzy && needs_fuzzy(typed))) continue;
          const double value = total(*typed);
          if (value > chosen_score) { chosen_score = value; chosen = typed; }
        }
      }
      // 2026-12-14 (14 keys, tablet gi7): a corrected sentence that does not lead by the margin was dropped from the
      // menu altogether, so a slip onto the key above, below or beside was lost even in the expanded candidates
      // (4,812 one-slip sentences of tune-1127 with the measured keys: the target nowhere in the first 30 for 44%).
      // The best of them now follows the typed choice instead; the typed choice still leads. Same sentences, same
      // scores, nothing more is built: one-slip target in the first 5 55.9% -> 62.7%, typed right unchanged
      // (first 74.5%, first 5 77.8%), cloud per key median 2.35 -> 2.40 ms, p90 13.9 -> 14.0 ms.
      // 14 keys only (slip_only): with 26 keys it put a wrong sentence second behind a correctly typed one
      // (今天晚上有空吗, then 今天晚上有龙马: 184 of 1,410 lexicon regression rows, none of them better for it).
      an<Sentence> fixed;
      double fixed_score = chosen_score;
      double kept_score = -std::numeric_limits<double>::infinity();
      for (const auto& sentence : *sentences) {
        if (!corrected(sentence)) continue;
        const double value = total(*sentence) - slip_margin * slips_of(sentence);
        if (value > fixed_score) { fixed_score = value; fixed = sentence; }
        if (slip_only && value > kept_score) { kept_score = value; kept_fix = sentence; }
      }
      if (fixed) {
        sentences->clear();
        sentences->push_back(fixed);
        sentences->push_back(chosen);
        return;
      }
    }
    if (near_choice && near_score > chosen_score) {
      sentences->clear();
      sentences->push_back(near_choice);
      if (typed_led) sentences->push_back(typed_led);
      if (near_led) sentences->push_back(near_led);
      sentences->push_back(chosen);
      if (fuzzy_choice && fuzzy_choice->text() != chosen->text() && fuzzy_choice->text() != near_choice->text())
        sentences->push_back(fuzzy_choice);
      if (kept_fix && kept_fix->text() != chosen->text() && kept_fix->text() != near_choice->text())
        sentences->push_back(kept_fix);
      return;
    }
  }
  sentences->clear();
  sentences->push_back(chosen);
  if (fuzzy_choice && fuzzy_choice->text() != chosen->text())
    sentences->push_back(fuzzy_choice);
  if (rime_best && rime_best != chosen && corrected(rime_best)) sentences->push_back(rime_best);
  if (kept_fix && kept_fix != rime_best && kept_fix->text() != chosen->text()) sentences->push_back(kept_fix);
}

namespace {
// ln P(text) under the word model, over its best split into model words (up to 8 characters); the first word
// is not scored as a sentence start (the 14-key schema does not pass the committed text).
double T9TextLogProb(const T9NgramModel* ngram, const string& text) {
  vector<size_t> at{0};
  for (size_t i = 0; i < text.size();) {
    const unsigned char c = static_cast<unsigned char>(text[i]);
    i += c < 0x80 ? 1 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : 4;
    at.push_back(std::min(i, text.size()));
  }
  const size_t n = at.size() - 1;
  struct State { double value; int32_t prev2, prev1; };
  vector<vector<State>> states(n + 1);
  constexpr size_t kStates = 4;
  for (size_t end = 1; end <= n; ++end) {
    auto& here = states[end];
    for (size_t start = end > 8 ? end - 8 : 0; start < end; ++start) {
      if (start && states[start].empty()) continue;
      const int32_t id = ngram->Id(text.substr(at[start], at[end] - at[start]));
      if (id == ::T9NgramModel::kUnseen && end - start > 1) continue;
      vector<State> from = start ? states[start] : vector<State>{{0, ::T9NgramModel::kUnseen, ::T9NgramModel::kUnseen}};
      for (const State& s : from) {
        const double value = s.value + (start ? ngram->LogProb3(s.prev2, s.prev1, id) : ngram->Start(id, false));
        const State next{value, s.prev1, id};
        auto same = std::find_if(here.begin(), here.end(), [&](const State& o) { return o.prev1 == id; });
        if (same != here.end()) { if (value > same->value) *same = next; continue; }
        if (here.size() < kStates) { here.push_back(next); continue; }
        auto worst = std::min_element(here.begin(), here.end(),
                                      [](const State& a, const State& b) { return a.value < b.value; });
        if (value > worst->value) *worst = next;
      }
    }
  }
  double best = -std::numeric_limits<double>::infinity();
  for (const State& s : states[n]) best = std::max(best, s.value);
  return best;
}
}  // namespace

void T9PreferMergedTailWord(const T9ScriptQuery& q, const T9NgramModel* ngram, double margin,
                            const an<DictEntry>& word, deque<an<Sentence>>* sentences) {
  if (!ngram || margin <= 0 || !word || sentences->empty()) return;
  const auto& sentence = sentences->front();
  if (sentence->text() == word->text) return;
  // 都是 -7.3 against 都啊 -15.5 goes first; 真的是 -8.2 against 真的啊 -9.6 does not (margin ln 20, the gate
  // used for other readings the letters only partly spell), nor 猪上树 against 智商啊.
  if (T9TextLogProb(ngram, word->text) <= T9TextLogProb(ngram, sentence->text()) + margin) return;
  auto first = New<Sentence>(q.translator->language());
  first->Extend(*word, q.end_of_input - q.start, word->weight);
  first->Offset(q.start);
  first->set_syllabifier(q.syllabifier);
  first->set_weight(sentence->weight());
  first->set_quality(sentence->quality());
  sentences->push_front(first);
}

}  // namespace rime
