// Windows desktop runner optimization config for SquadMic.
// Configures compact default window sizing + always-on-top mini-HUD helper flag.
#pragma once

namespace squadmic {

inline constexpr int kDefaultWindowWidth = 380;
inline constexpr int kDefaultWindowHeight = 640;
inline constexpr int kMiniHudWidth = 300;
inline constexpr int kMiniHudHeight = 360;

// Privacy guarantee: SquadMic never creates or saves audio files to disk.
inline constexpr bool kSavesAudioFiles = false;

}  // namespace squadmic
