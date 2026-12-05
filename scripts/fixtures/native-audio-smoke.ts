import { isTauriWebView } from '../../frontend/src/lib/desktopWebView'
import { installNotificationAudioPrimer, playNotificationSound, unlockNotificationAudio } from '../../frontend/src/lib/notificationAudio'
import { installTTSAudioPrimer, speak, stop, unlockTTSAudio } from '../../frontend/src/lib/ttsAudio'
import { audioSmokeFixture } from './audio-fixture'

// A short PCM fixture keeps device verification quiet. It is requested only
// by the test's explicit notification/TTS calls, never as an unlock primer.
async function check() {
  const assert = (condition: unknown, message: string) => { if (!condition) throw new Error(message) }
  assert(isTauriWebView(), 'Native host marker is missing')
  assert(!navigator.userActivation?.hasBeenActive, 'Audio must work before the first gesture on this page')
  const OriginalAudio = window.Audio
  const OriginalContext = window.AudioContext
  const elements: HTMLAudioElement[] = []
  const contexts: AudioContext[] = []
  let dummyBuffers = 0
  let sourceStarts = 0
  window.Audio = new Proxy(OriginalAudio, { construct(target, args) {
    const element = Reflect.construct(target, args) as HTMLAudioElement
    elements.push(element)
    return element
  } })
  window.AudioContext = new Proxy(OriginalContext, { construct(target, args) {
    const context = Reflect.construct(target, args) as AudioContext
    const buffer = context.createBuffer.bind(context)
    context.createBuffer = (...args) => { dummyBuffers++; return buffer(...args) }
    const source = context.createBufferSource.bind(context)
    context.createBufferSource = () => {
      const node = source()
      const start = node.start.bind(node)
      node.start = (...args) => { sourceStarts++; start(...args) }
      return node
    }
    contexts.push(context)
    return context
  } })
  const cleanups = [installNotificationAudioPrimer(), installTTSAudioPrimer()]
  try {
    document.dispatchEvent(new Event('pointerdown'))
    assert(await unlockNotificationAudio(), 'Native notifications unexpectedly require unlocking')
    unlockTTSAudio()
    assert(elements.length === 0 && contexts.length === 0, 'Startup/interaction opened dummy audio')
    await playNotificationSound()
    assert(elements.length === 0 && contexts.length === 0, 'Notification playback did not use the native player')
    speak(audioSmokeFixture(), 'audio-smoke')
    const deadline = Date.now() + 5000
    while (Date.now() < deadline && (!sourceStarts || contexts[0]?.state !== 'closed')) {
      await new Promise(resolve => setTimeout(resolve, 25))
    }
    assert(sourceStarts === 1 && dummyBuffers === 0, 'TTS failed or created a dummy buffer')
    assert(contexts[0]?.state === 'closed' && contexts[0].currentTime > 0, 'TTS did not play and release its audio output')

    const legacyAudio = new OriginalAudio('/silence.mp3')
    await legacyAudio.play()
    assert(legacyAudio.paused && legacyAudio.currentTime === 0, 'Legacy silent MP3 started playing')
    const legacy = new OriginalContext()
    contexts.push(legacy)
    const primer = legacy.createBufferSource()
    primer.buffer = legacy.createBuffer(1, 1, legacy.sampleRate)
    primer.connect(legacy.destination)
    primer.start(0)
    await legacy.resume()
    const idleDeadline = Date.now() + 5000
    while (legacy.state !== 'suspended' && Date.now() < idleDeadline) {
      await new Promise(resolve => setTimeout(resolve, 25))
    }
    assert(legacy.state === 'suspended', 'Legacy TTS primer kept audio output active')
    const requested = legacy.createBufferSource()
    requested.buffer = await legacy.decodeAudioData(audioSmokeFixture())
    requested.connect(legacy.destination)
    const ended = new Promise(resolve => { requested.onended = resolve })
    requested.start()
    await Promise.race([ended, new Promise((_, reject) => setTimeout(() => reject(new Error('Legacy TTS playback did not resume')), 5000))])
    return { passed: true, noSilentPrimer: true, notificationWithoutGesture: true, ttsWithoutGesture: true }
  } finally {
    cleanups.forEach(cleanup => cleanup())
    stop()
    elements.forEach(element => element.pause())
    await Promise.all(contexts.filter(context => context.state !== 'closed').map(context => context.close()))
    window.Audio = OriginalAudio
    window.AudioContext = OriginalContext
  }
}

void check().catch(error => ({ passed: false, error: String(error) })).then(async result => {
  Object.assign(window, { __lumiverseAudioResult: result })
  const status = document.getElementById('audio')
  if (status) status.textContent = result.passed ? 'Native audio verified' : JSON.stringify(result)
  await fetch('/audio-check', { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(result) })
})
