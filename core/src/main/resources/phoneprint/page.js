// Written for old browsers on purpose: this page is the way in for devices that have no other.
(function () {
  var token = '{{TOKEN}}';
  function el(id) { return document.getElementById(id); }
  var form = el('form'), file = el('file'), note = el('note'), bar = el('bar'), send = el('send');
  function call(method, url, body, done, progress) {
    var x = new XMLHttpRequest();
    x.open(method, url);
    x.setRequestHeader('X-Print-Token', token);
    if (body) x.setRequestHeader('Content-Type', 'application/octet-stream');
    if (progress && x.upload) x.upload.onprogress = progress;
    x.onload = function () { done(x.status, x.responseText); };
    x.onerror = function () { done(0, 'The phone did not answer. Is it still on this Wi-Fi?'); };
    x.send(body);
  }
  function check(id) { var c = el(id); return c && c.checked ? '1' : '0'; }
  form.onsubmit = function (e) {
    if (e.preventDefault) e.preventDefault();
    var f = file.files && file.files[0];
    if (!f) { note.innerHTML = 'Choose a file first.'; file.focus(); return false; }
    send.disabled = true; bar.hidden = false; bar.value = 0; note.innerHTML = 'Sending';
    call('POST', '/print?name=' + encodeURIComponent(f.name) + '&copies=' + encodeURIComponent(el('copies').value) + '&mono=' + check('mono') + '&duplex=' + check('duplex') + '&fill=' + check('fill'),
      f, function (status, text) {
        send.disabled = false; bar.hidden = true;
        note.innerHTML = ''; note.appendChild(document.createTextNode(text));
        if (status === 200) form.reset();
        refresh();
      }, function (p) { if (p.lengthComputable) bar.value = 100 * p.loaded / p.total; });
    return false;
  };
  function refresh() {
    call('GET', '/status', null, function (status, text) {
      if (status !== 200) return;
      var s; try { s = JSON.parse(text); } catch (e) { return; }
      if (el('state').firstChild.nodeValue !== s.state) el('state').firstChild.nodeValue = s.state;
      el('state').className = s.ok ? 'state' : 'state bad';
      var list = el('jobs'); list.innerHTML = '';
      el('jobsbox').hidden = !s.jobs.length;
      for (var i = 0; i < s.jobs.length; i++) (function (j) {
        var li = document.createElement('li');
        li.appendChild(document.createTextNode(j.name + ' '));
        var q = document.createElement('div'); q.className = 'quiet'; q.appendChild(document.createTextNode(j.state)); li.appendChild(q);
        if (j.open) {
          var b = document.createElement('button'); b.className = 'small'; b.type = 'button';
          b.appendChild(document.createTextNode('Cancel')); b.setAttribute('aria-label', 'Cancel ' + j.name);
          b.onclick = function () { call('POST', '/cancel?id=' + j.id, null, refresh); };
          li.appendChild(b);
        }
        list.appendChild(li);
      })(s.jobs[i]);
    });
  }
  refresh(); setInterval(refresh, 4000);
})();
