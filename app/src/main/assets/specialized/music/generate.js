'use strict';

const stepsPerQuarter = 4;
const ticksPerQuarter = 480;
const checkpoint = new URL('checkpoint/', document.baseURI).href.replace(/\/$/, '');

function variableLength(value) {
  const bytes = [value & 0x7f];
  for (value >>>= 7; value > 0; value >>>= 7) bytes.unshift((value & 0x7f) | 0x80);
  return bytes;
}

// General MIDI format 0. Keep the final step even when the last beat contains a rest.
function makeMidi(sequence) {
  const tick = step => Math.round(step * ticksPerQuarter / stepsPerQuarter);
  const events = [{ time: 0, order: 0, bytes: [0xff, 0x51, 3, 0x07, 0xa1, 0x20] }];
  const channels = new Map();
  for (const note of sequence.notes) {
    if (!note.isDrum && !channels.has(note.instrument || 0)) {
      const channel = channels.size;
      channels.set(note.instrument || 0, channel);
      events.push({ time: 0, order: 0, bytes: [0xc0 | channel, note.program || 0] });
    }
    const channel = note.isDrum ? 9 : channels.get(note.instrument || 0);
    events.push({ time: tick(note.quantizedStartStep), order: 2, bytes: [0x90 | channel, note.pitch, note.velocity || 80] });
    events.push({ time: tick(note.quantizedEndStep), order: 1, bytes: [0x80 | channel, note.pitch, 0] });
  }
  events.sort((a, b) => a.time - b.time || a.order - b.order);
  const track = [];
  let previous = 0;
  for (const event of events) {
    track.push(...variableLength(event.time - previous), ...event.bytes);
    previous = event.time;
  }
  track.push(...variableLength(Math.max(0, tick(sequence.totalQuantizedSteps) - previous)), 0xff, 0x2f, 0);
  const length = track.length;
  const header = [0x4d, 0x54, 0x68, 0x64, 0, 0, 0, 6, 0, 0, 0, 1, ticksPerQuarter >>> 8, ticksPerQuarter & 0xff];
  const trackHeader = [0x4d, 0x54, 0x72, 0x6b, length >>> 24, (length >>> 16) & 0xff, (length >>> 8) & 0xff, length & 0xff];
  return btoa(String.fromCharCode(...header, ...trackHeader, ...track));
}

async function trio(seed) {
  const model = new music_vae.MusicVAE(checkpoint);
  try {
    await model.initialize();
    if (!Number.isSafeInteger(seed)) return (await model.sample(1))[0];
    const latent = tf.randomNormal([1, model.zDims], 0, 1, 'float32', seed);
    try {
      return (await model.decode(latent, 0))[0];
    } finally {
      latent.dispose();
    }
  } finally {
    model.dispose();
  }
}

async function continueMelody(notes, chords) {
  if (!Array.isArray(notes) || notes.length < 1 || notes.length > 64) throw new Error('Для ImprovRNN нужны от 1 до 64 исходных нот.');
  if (!Array.isArray(chords) || chords.length < 1 || chords.length > 16 || chords.some(chord => typeof chord !== 'string' || chord.length > 16)) {
    throw new Error('Для ImprovRNN нужны от 1 до 16 аккордов.');
  }
  const melody = notes.map(({ pitch, quantizedStartStep, quantizedEndStep }) => {
    if (!Number.isInteger(pitch) || pitch < 48 || pitch > 83 || !Number.isInteger(quantizedStartStep) ||
        !Number.isInteger(quantizedEndStep) || quantizedStartStep < 0 || quantizedEndStep <= quantizedStartStep || quantizedEndStep > 128) {
      throw new Error('ImprovRNN принимает ноты MIDI 48–83 и положительную длину ноты в диапазоне 0–128 шагов.');
    }
    return { pitch, quantizedStartStep, quantizedEndStep };
  }).sort((a, b) => a.quantizedStartStep - b.quantizedStartStep);
  if (melody.some((note, index) => index > 0 && note.quantizedStartStep < melody[index - 1].quantizedEndStep)) {
    throw new Error('Для ImprovRNN исходная мелодия должна быть одноголосной.');
  }
  const end = melody[melody.length - 1].quantizedEndStep;
  const model = new music_rnn.MusicRNN(checkpoint);
  try {
    await model.initialize();
    const continuation = await model.continueSequence({
      notes: melody, quantizationInfo: { stepsPerQuarter }, totalQuantizedSteps: end,
    }, 16, 0.9, chords);
    const nextNotes = continuation.notes.map(note => ({
      ...note,
      quantizedStartStep: end + note.quantizedStartStep,
      quantizedEndStep: end + note.quantizedEndStep,
    }));
    return { notes: [...melody, ...nextNotes], totalQuantizedSteps: end + 16 };
  } finally {
    model.dispose();
  }
}

window.generateMusic = async ({ model, notes, chords, seed }) => {
  try {
    await tf.setBackend('cpu');
    await tf.ready();
    const sequence = model === 'musicvae' ? await trio(seed) : await continueMelody(notes, chords);
    if (!sequence.notes.length) throw new Error('Модель вернула пустую последовательность нот.');
    AxikoMusicResult.done(makeMidi(sequence));
  } catch (error) {
    AxikoMusicResult.failed(error instanceof Error ? error.message : String(error));
  }
};
