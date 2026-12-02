/* The phone's camera as a live picture: the card on the phone panel and the camera's own screen use it. */
(function () {
  'use strict';
  const h = ui.h;

  function report(error) {
    ui.toast((error && error.message ? error.message : String(error)).replace(/^(?:[a-z_][\w$]*\.)+[A-Z][\w$]*: /, ''));
  }

  /**
   * Draws the camera into holder. options: {auto: start at once, page: the camera's own screen}.
   * Returns {stop} for a page that goes away.
   */
  function mount(holder, options) {
    const settings = options || {};
    const state = { on: false, facing: 'back', cameras: [], allowed: true, error: '' };
    const picture = h('img', { class: 'camera-picture', alt: 'Камера телефона' });
    const frame = h('div', { class: 'camera-frame' }, picture);
    const tools = h('div', { class: 'camera-tools' });
    const note = h('p', { class: 'muted camera-note', hidden: true });
    holder.classList.add('camera-view');
    holder.replaceChildren(frame, note, tools);

    async function load() {
      try {
        const got = await axiko.native('phone.camera.status');
        state.allowed = got.allowed;
        state.cameras = got.cameras || [];
        if (state.cameras.length && !state.cameras.includes(state.facing)) state.facing = state.cameras[0];
      } catch (error) { report(error); }
      draw();
    }
    function start() {
      state.on = true;
      state.error = '';
      // A new address each time: the browser opens a new stream instead of showing the last picture.
      picture.src = '/__axiko/camera?facing=' + encodeURIComponent(state.facing) + '&t=' + Date.now();
      draw();
    }
    function stop() {
      state.on = false;
      picture.removeAttribute('src');
      draw();
    }
    function snapshot() {
      if (!picture.naturalWidth) return;
      const canvas = document.createElement('canvas');
      canvas.width = picture.naturalWidth;
      canvas.height = picture.naturalHeight;
      canvas.getContext('2d').drawImage(picture, 0, 0);
      canvas.toBlob(blob => {
        if (!blob) return;
        const link = h('a', { href: URL.createObjectURL(blob), download: 'camera-' + new Date().toISOString().replace(/[:.]/g, '-') + '.jpg' });
        document.body.append(link);
        link.click();
        link.remove();
        setTimeout(() => URL.revokeObjectURL(link.href), 10000);
      }, 'image/jpeg', 0.92);
    }
    function tool(icon, text, run, kind) {
      return h('button', { class: 'btn small ' + (kind || ''), onclick: run }, ui.icon(icon), h('span', {}, text));
    }
    function draw() {
      holder.classList.toggle('on', state.on);
      frame.hidden = !state.on;
      note.hidden = !state.error;
      note.textContent = state.error ? ui.t(state.error) : '';
      if (!state.allowed) {
        tools.replaceChildren(tool('camera', 'Разрешить на телефоне', async () => {
          try {
            const granted = await axiko.call('lib/axiko', 'permission', ['CAMERA']);
            if (!granted) ui.toast('Откройте Axiko на телефоне');
          } catch (error) { report(error); }
          load();
        }));
        return;
      }
      const other = state.cameras.find(facing => facing !== state.facing && facing !== 'external');
      tools.replaceChildren(...[
        state.on ? tool('stop', 'Выключить', stop) : tool('camera', 'Показать камеру', start, 'primary'),
        other && tool('swap', state.facing === 'front' ? 'Основная камера' : 'Фронтальная камера', () => {
          state.facing = other;
          if (state.on) start(); else draw();
        }),
        state.on && tool('download', 'Снимок', snapshot),
        state.on && frame.requestFullscreen && tool('expand', 'Во весь экран', () => frame.requestFullscreen().catch(() => {})),
        !settings.page && tool('grid', 'Открыть отдельно', () => {
          stop();
          axiko.open('ui/phone/camera.html');
        })].filter(Boolean));
    }
    picture.addEventListener('error', async () => {
      if (!state.on) return;
      let reason = 'Камера не открылась';
      try {
        const got = await axiko.native('phone.camera.status');
        state.allowed = got.allowed;
        if (got.error) reason = got.error;
      } catch (error) { /* the reason stays general */ }
      state.on = false;
      state.error = reason;
      picture.removeAttribute('src');
      draw();
    });
    // The camera is the phone's: it is let go as soon as this page is out of sight.
    const hidden = () => { if (document.hidden && state.on) stop(); };
    document.addEventListener('visibilitychange', hidden);
    window.addEventListener('pagehide', stop);
    load().then(() => { if (settings.auto && state.allowed) start(); });
    return {
      stop: function () {
        stop();
        document.removeEventListener('visibilitychange', hidden);
      }
    };
  }

  window.PhoneCamera = { mount: mount };
})();
