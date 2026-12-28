#pragma once
#include <string>
#include <vector>

namespace rime { class Context; }

namespace cyime {
bool RefineOmission(rime::Context* context);
// Called under the engine lock, before any schema/session is created.
// user_dir: what the user hid or pinned. shared_dir: the deployed set in use (RimePaths.active).
void InitializeCandidatePolicy(const std::string& user_dir, const std::string& shared_dir);
bool HideCandidate(const std::string& text);
bool RestoreCandidate(const std::string& text);
// Texts hidden by the former long-press "delete"; kept only so they can be restored.
std::vector<std::string> HiddenCandidates();
}
