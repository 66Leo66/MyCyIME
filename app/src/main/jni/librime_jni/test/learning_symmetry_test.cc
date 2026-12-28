// Link with the host replay's rime-static and dependencies. Pass a fresh directory as argv[1].
// 2026-12-14 (his 吗 over 嘛): one commit changes only the committed word's own record, one reading's learned words go
// by long-run use, so picking wrong once and picking back once weigh the same and nothing else moves.
#include <rime/dict/level_db.h>
#include <rime/dict/table.h>
#include <rime/dict/user_db.h>
#include <rime/dict/user_dictionary.h>
#include <filesystem>
#include <iostream>

using namespace rime;

static string First(UserDictionary& user) {
  UserDictEntryIterator it;
  user.LookupWords(&it, "ma", false, 0, nullptr);
  return it.exhausted() ? string() : it.Peek()->text;
}

int main(int argc, char** argv) {
  if (argc != 2 || !std::filesystem::create_directory(argv[1])) return 1;
  const auto root = rime::path(argv[1]);
  auto table = New<Table>(root / "test.table.bin");
  if (!table->Build({"ma", "mo"}, {}, 0) || !table->Save() || !table->Load()) return 2;
  auto db = New<LevelDb>(root / "test.userdb", "test", "userdb");
  UserDictionary user("test", db);
  user.Attach(table, nullptr);
  if (!user.Load()) return 3;
  auto entry = [](const string& text) { DictEntry e; e.text = text; e.code.assign({0}); return e; };
  auto row = [&](const string& text) { string v; db->Fetch("ma \t" + text, &v); return v; };
  // A habit of 40.
  for (int i = 0; i < 40; ++i) if (!user.UpdateEntry(entry("吗"), 1)) return 4;
  const string habit = row("吗");
  // A few picks of the other word leave the habit first and its record untouched (before: two picks cut it to 0.5).
  for (int i = 0; i < 3; ++i) if (!user.UpdateEntry(entry("嘛"), 1)) return 5;
  if (First(user) != "吗") { std::cerr << "3 picks of 嘛 passed 40 of 吗\n"; return 6; }
  if (row("吗") != habit) { std::cerr << "picking 嘛 changed 吗: " << row("吗") << "\n"; return 7; }
  // Taking the picks back restores the very same order.
  if (user.Unlearn("嘛", 3) != 3 || First(user) != "吗") return 8;
  // Equal use: the one used last leads; one more use of the other is enough to lead again.
  for (int i = 0; i < 3; ++i) if (!user.UpdateEntry(entry("妈"), 1)) return 9;
  for (int i = 0; i < 3; ++i) if (!user.UpdateEntry(entry("码"), 1)) return 10;
  UserDictEntryIterator it;
  user.LookupWords(&it, "ma", false, 0, nullptr);
  vector<string> order;
  for (; !it.exhausted(); it.Next()) order.push_back(it.Peek()->text);
  if (order.size() < 3 || order[0] != "吗" || order[1] != "码" || order[2] != "妈") return 11;
  if (!user.UpdateEntry(entry("妈"), 1)) return 12;
  it = UserDictEntryIterator();
  user.LookupWords(&it, "ma", false, 0, nullptr);
  order.clear();
  for (; !it.exhausted(); it.Next()) order.push_back(it.Peek()->text);
  if (order[1] != "妈" || order[2] != "码") return 13;
  // A row written before the long-run field reads its commits as long-run use.
  UserDbValue old("c=344 d=2.19 t=100");
  if (old.lee != -1.0 || old.LongEvidence(100) != 344.0) return 14;
  UserDbValue packed(old.Pack());
  if (packed.Pack().find(" l=") != string::npos) return 15;  // not written until the entry is next updated
  std::cout << "learning symmetry checks passed\n";
  return 0;
}
