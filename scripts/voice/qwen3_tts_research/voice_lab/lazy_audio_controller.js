// Only a deliberate play action attaches a media source. Retain at most one player.
const voiceAudioStates = new WeakMap();
let voiceAudioId = 0;
function setupVoiceAudio(audio) {
  if (voiceAudioStates.has(audio)) return voiceAudioStates.get(audio);
  const source = audio.dataset.src || audio.getAttribute("src");
  if (!source) return null;
  audio.dataset.src = source;
  if (audio.hasAttribute("src")) { audio.removeAttribute("src"); audio.load(); }
  audio.preload = "none";
  audio.tabIndex = 0;
  audio.hidden = true;
  if (!audio.id) {
    do { voiceAudioId += 1; audio.id = "voice-audio-" + voiceAudioId; }
    while (document.querySelectorAll('[id="' + audio.id + '"]').length > 1);
  }
  const action = document.createElement("div");
  action.className = "audio-action";
  const button = document.createElement("button");
  button.type = "button";
  button.className = "audio-load-play";
  button.textContent = "再生";
  button.setAttribute("aria-controls", audio.id);
  const label = (audio.getAttribute("aria-labelledby") || "").split(/\s+/)
    .map(id => document.getElementById(id)?.textContent || "").join(" ").trim()
    || audio.closest("article")?.querySelector(".name")?.textContent || "音声";
  button.setAttribute("aria-label", label + "を再生");
  const status = document.createElement("span");
  status.className = "audio-playback-status";
  status.setAttribute("role", "status");
  status.setAttribute("aria-live", "polite");
  action.append(button, status);
  audio.before(action);
  const state = {source, button, status, position: 0, generation: 0};
  voiceAudioStates.set(audio, state);
  button.addEventListener("click", () => { void playVoiceAudio(audio, true); });
  audio.addEventListener("playing", () => { state.status.textContent = ""; });
  audio.addEventListener("play", () => {
    document.querySelectorAll("audio[src]").forEach(other => {
      if (other !== audio) releaseVoiceAudio(other);
    });
  });
  audio.addEventListener("ended", () => { state.position = 0; });
  audio.addEventListener("error", () => {
    if (audio.hasAttribute("src")) failVoiceAudio(audio);
  });
  return state;
}
function releaseVoiceAudio(audio) {
  const state = voiceAudioStates.get(audio);
  if (!state) return;
  if (Number.isFinite(audio.currentTime)) state.position = audio.ended ? 0 : audio.currentTime;
  state.generation += 1;
  audio.pause();
  if (audio.hasAttribute("src")) { audio.removeAttribute("src"); audio.load(); }
  audio.hidden = true;
  state.button.hidden = false;
  state.button.textContent = "再生";
  state.status.textContent = "";
}
function failVoiceAudio(audio, name = "") {
  const state = voiceAudioStates.get(audio);
  if (!state) return;
  releaseVoiceAudio(audio);
  state.button.textContent = "再試行";
  state.status.textContent = name === "NotAllowedError"
    ? "再生を許可できませんでした。もう一度押してください。"
    : "音声を読み込めませんでした。再試行してください。";
}
async function playVoiceAudio(audio, focusControls = false) {
  const state = setupVoiceAudio(audio);
  if (!state) return;
  document.querySelectorAll("audio[src]").forEach(other => {
    if (other !== audio) releaseVoiceAudio(other);
  });
  const generation = ++state.generation;
  state.button.hidden = true;
  state.status.textContent = "読み込み中…";
  audio.hidden = false;
  if (focusControls) audio.focus({preventScroll: true});
  if (!audio.hasAttribute("src")) {
    const resume = state.position;
    audio.addEventListener("loadedmetadata", () => {
      if (state.generation === generation && resume > 0 && Number.isFinite(audio.duration)) {
        audio.currentTime = Math.min(resume, Math.max(0, audio.duration - 0.01));
      }
    }, {once: true});
    audio.src = state.source;
  }
  try {
    await audio.play();
    if (state.generation === generation) state.status.textContent = "";
  } catch (error) {
    if (state.generation === generation && error.name !== "AbortError") failVoiceAudio(audio, error.name);
  }
}
