// Older Lumiverse servers unconditionally played these two autoplay probes.
(() => {
  if (window.__LUMIVERSE_LEGACY_AUDIO_GUARDED__) return;
  Object.defineProperty(window, '__LUMIVERSE_LEGACY_AUDIO_GUARDED__', { value: true });
  const play = HTMLMediaElement.prototype.play;
  HTMLMediaElement.prototype.play = function () {
    if (this instanceof HTMLAudioElement && this.src === location.origin + '/silence.mp3') {
      return Promise.resolve();
    }
    return play.call(this);
  };

  const sourceNode = window.AudioBufferSourceNode?.prototype;
  const audioContext = (window.AudioContext || window.webkitAudioContext)?.prototype;
  if (!sourceNode || !audioContext) return;

  const start = sourceNode.start;
  const resume = audioContext.resume;
  const parked = new WeakSet();
  const started = new WeakSet();
  audioContext.resume = function () {
    return parked.has(this) ? Promise.resolve() : resume.call(this);
  };
  sourceNode.start = function (...args) {
    const context = this.context;
    if (!audioContext.isPrototypeOf(context)) return start.apply(this, args);

    const buffer = this.buffer;
    if (args.length === 1 && args[0] === 0 && !this.loop && buffer?.length === 1 &&
        buffer.numberOfChannels === 1 && buffer.sampleRate === context.sampleRate &&
        buffer.getChannelData(0)[0] === 0) {
      if (!started.has(context) && !parked.has(context)) {
        parked.add(context);
        // The old primer connected its gain node and may already have resumed.
        // Release that idle output until a real TTS buffer is ready.
        context.suspend().catch(() => {});
      }
      return;
    }

    if (parked.delete(context)) resume.call(context).catch(() => {});
    start.apply(this, args);
    started.add(context);
  };
})();
