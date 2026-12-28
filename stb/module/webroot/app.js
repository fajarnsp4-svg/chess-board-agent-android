/* WebUI modul KernelSU Next: Mi 17 CDP Direct Bridge (tanpa ADB). */
(function(){
  'use strict';
  const MOD = '/data/adb/modules/mi17_cdp_direct';
  const CTL = MOD + '/ctl.sh';
  const $ = id => document.getElementById(id);
  const pill = $('pill'), pillText = $('pillText'), err = $('err');
  const btnStart = $('btnStart'), btnStop = $('btnStop'), btnRestart = $('btnRestart');
  const togAuto = $('togAuto');
  let busy = false, timer = null, lastAuto = null;

  function hasKsu(){ return typeof ksu !== 'undefined' && typeof ksu.exec === 'function'; }

  function exec(cmd){
    return new Promise((resolve, reject) => {
      if(!hasKsu()){ reject(new Error('Bridge KernelSU tidak tersedia. Buka WebUI dari Manager KernelSU.')); return; }
      const cb = 'cdp_cb_' + Date.now() + '_' + Math.random().toString(36).slice(2);
      let done = false;
      const finish = (code, out, stderr) => {
        if(done) return; done = true;
        try{ delete window[cb]; }catch(_){}
        clearTimeout(t);
        if(code === 0) resolve(String(out || '').trim());
        else reject(new Error(String(stderr || out || ('exit ' + code)).trim()));
      };
      window[cb] = function(code, out, stderr){ finish(code, out, stderr); };
      const t = setTimeout(() => {
        if(!done){ done = true; try{ delete window[cb]; }catch(_){} reject(new Error('timeout')); }
      }, 15000);
      try{ ksu.exec(cmd, '{}', cb); }
      catch(e){ clearTimeout(t); delete window[cb]; reject(e); }
    });
  }

  async function ctl(args){
    const out = await exec('sh ' + CTL + ' ' + args);
    const lines = out.split('\n').map(s => s.trim()).filter(Boolean);
    for(let i = lines.length - 1; i >= 0; i--){
      if(lines[i][0] === '{'){ try{ return JSON.parse(lines[i]); }catch(_){} }
    }
    return { raw: out };
  }

  function showErr(msg){ err.textContent = msg || ''; err.hidden = !msg; }

  function render(s){
    const on = Number(s.running) === 1;
    pill.className = 'pill ' + (on ? 'on' : 'off');
    pillText.textContent = on ? ('Berjalan · PID ' + s.pid) : 'Mati';
    $('vPid').textContent = on ? String(s.pid) : '-';
    $('vClients').textContent = String(s.clients == null ? '-' : s.clients);
    $('vDevtools').textContent = s.devtools || '-';
    $('vFg').textContent = s.fg || '-';
    $('vLog').textContent = s.log || '—';
    const lg = $('vLog'); lg.scrollTop = lg.scrollHeight;
    if(lastAuto === null || !busy) togAuto.checked = Number(s.autostart) !== 0;
    btnStart.disabled = busy || on;
    btnStop.disabled = busy || !on;
    btnRestart.disabled = busy;
  }

  async function refresh(){
    if(busy) return;
    try{
      const s = await ctl('status');
      render(s);
      showErr('');
      // Endpoint jaringan diambil sekali (tidak berubah tiap 2 dtk).
      if(!$('vLan').dataset.ready){
        try{
          const net = await exec('ip -4 addr show wlan0');
          const m = net.match(/inet (\d+\.\d+\.\d+\.\d+)/);
          if(m){ $('vLan').textContent = m[1] + ':9239'; $('vLan').dataset.ready = '1'; }
        }catch(_){}
      }
      if(!$('vTs').dataset.ready){
        try{
          const net = await exec('ip -4 addr show tailscale0');
          const m = net.match(/inet (\d+\.\d+\.\d+\.\d+)/);
          if(m){ $('vTs').textContent = m[1] + ':9239'; $('vTs').dataset.ready = '1'; }
        }catch(_){}
      }
    }catch(e){ showErr(String(e.message || e)); }
  }

  async function action(args){
    if(busy) return;
    busy = true; render({running:0, pid:0, clients:0, autostart:Number(togAuto.checked)});
    try{
      await ctl(args);
      showErr('');
    }catch(e){ showErr(String(e.message || e)); }
    finally{ busy = false; await refresh(); }
  }

  btnStart.addEventListener('click', () => action('start'));
  btnStop.addEventListener('click', () => action('stop'));
  btnRestart.addEventListener('click', () => action('restart'));
  togAuto.addEventListener('change', async () => {
    const want = togAuto.checked;
    lastAuto = want ? 1 : 0;
    try{ await ctl(want ? 'autostart-on' : 'autostart-off'); showErr(''); }
    catch(e){ showErr(String(e.message || e)); togAuto.checked = !want; }
    finally{ lastAuto = null; }
  });

  refresh();
  timer = setInterval(refresh, 2000);
})();
