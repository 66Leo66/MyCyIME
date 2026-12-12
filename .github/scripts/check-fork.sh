#!/usr/bin/env bash
set -euo pipefail
# The complete upstream test suite is also available from test.yml.
tests=(
  ClipboardSyncBridgeTest PrivateClipMemoryTest AppUpdateCatalogTest ReleaseNotesTest
  WeTypeClientSyncTest WeTypeProtocolTest WeTypeWebSocketTest ClipboardRelayTest
  ClipboardBarObserverTest ClipboardBarSuggestionTest ClipboardCapsuleWidthsTest
  ClipboardImagePreviewStateTest ClipboardPreviewTextTest InstallIntegrityTest
  EnglishCompletionOffTest SelectedEnglishCompletionTest EnglishLiteralInputTest
  EnglishNextWordsTest IndependentWordSuggestionsTest PredictionSwitchesRenderTest
  LetterSwipeCursorPresetTest PunctuationKeySymbolsTest EnterSwipeClipboardTest
  LetterSwipeCursorTest QwertyRowOptionsTest QwertySwipeSymbolsTest QwertyEnglishSymbolsTest
  SettingsSearchTest SettingsSearchCoverageTest KeySettingsBackupTest KeyboardInputPreferencesTest
  AssociationRightKeyTest CandidateEdgeFadeTest ExpandedPageHidesStripTest CandidateEdgeFadeColorTest
  AssociationHideButtonTest CandidateBarFeedbackTest CandidateModeMatrixTest ExpandedAssociationRowTest
  CandidateCloseRightTest CandidateExpansionArrowTest CandidatePullExpandTest CandidateGapTapTest
  ExpandedCandidateScrollTest GlideInputPreviewTest GlideCandidatePreviewRenderTest
  CandidateStrokeFilterTest CandidateCancelSettingRenderTest
)
filters=()
for name in "${tests[@]}"; do filters+=(--tests "*.$name"); done
export CYIME_RENDER_OUT="$PWD/app/build/reports/mycyime-renders"
mkdir -p "$CYIME_RENDER_OUT"
./gradlew --no-daemon --max-workers=2 -Pkotlin.daemon.jvmargs=-Xmx6g \
  :app:testDebugUnitTest "${filters[@]}" "$@"
