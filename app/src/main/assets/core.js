'use strict';
// Pure logic: no DOM, so it can be tested with Node.
const PROVIDERS = {
  local:      {name:'On this phone (offline)', type:'local', url:''},
  openai:     {name:'OpenAI', type:'openai', url:'https://api.openai.com/v1'},
  anthropic:  {name:'Anthropic', type:'anthropic', url:'https://api.anthropic.com/v1'},
  gemini:     {name:'Google Gemini', type:'gemini', url:'https://generativelanguage.googleapis.com/v1beta'},
  openrouter: {name:'OpenRouter', type:'openai', url:'https://openrouter.ai/api/v1'},
  groq:       {name:'Groq', type:'openai', url:'https://api.groq.com/openai/v1'},
  mistral:    {name:'Mistral', type:'openai', url:'https://api.mistral.ai/v1'},
  deepseek:   {name:'DeepSeek', type:'openai', url:'https://api.deepseek.com/v1'},
  ollama:     {name:'Ollama (your computer)', type:'openai', url:'http://192.168.1.10:11434/v1'},
  lmstudio:   {name:'LM Studio (your computer)', type:'openai', url:'http://192.168.1.10:1234/v1'},
  custom:     {name:'Other OpenAI-compatible', type:'openai', url:''}
};

const esc = s => String(s).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));

// Everything is escaped first, so model or web text can never inject HTML.
function inline(s) {
  return s.split(/(`[^`]+`)/).map(p => p.startsWith('`') && p.length > 2 ? '<code>' + p.slice(1,-1) + '</code>'
    : p.replace(/\*\*([^*]+)\*\*/g,'<b>$1</b>').replace(/\*([^*\n]+)\*/g,'<i>$1</i>')
       .replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g,'<a href="$2">$1</a>')).join('');
}
function markdown(src) {
  return esc(src).split('```').map((part, i) => {
    if (i % 2) return '<pre><button class="copy" data-a="copyCode">Copy</button><code>' + part.replace(/^[\w+#-]*\n/, '') + '</code></pre>';
    let out = '', list = '', table = false;
    const close = () => { if (list) out += '</' + list + '>'; if (table) out += '</table>'; list = ''; table = false; };
    for (const line of part.split('\n')) {
      let m;
      if (/^\s*\|.*\|\s*$/.test(line)) {
        if (/^[\s|:-]+$/.test(line)) continue;
        if (!table) { close(); out += '<table>'; table = true; }
        out += '<tr>' + line.trim().slice(1,-1).split('|').map(c => '<td>' + inline(c.trim()) + '</td>').join('') + '</tr>';
      } else if ((m = line.match(/^\s*(?:([-*])|\d+\.)\s+(.*)/))) {
        const tag = m[1] ? 'ul' : 'ol';
        if (list !== tag) { close(); out += '<' + tag + '>'; list = tag; }
        out += '<li>' + inline(m[2]) + '</li>';
      } else {
        close();
        if ((m = line.match(/^#{1,6}\s+(.*)/))) out += '<h3>' + inline(m[1]) + '</h3>';
        else if (line.trim()) out += '<p>' + inline(line) + '</p>';
      }
    }
    close();
    return out;
  }).join('');
}

function chunk(text, size = 1000, overlap = 150) {
  const out = []; let i = 0;
  text = text.replace(/\r/g,'').trim();
  while (i < text.length) {
    let end = Math.min(i + size, text.length);
    if (end < text.length) {
      const cut = Math.max(text.lastIndexOf('\n', end), text.lastIndexOf('. ', end));
      if (cut > i + size / 2) end = cut + 1;
    }
    out.push(text.slice(i, end));
    if (end >= text.length) break;
    i = end - overlap;
  }
  return out;
}

const words = s => s.toLowerCase().match(/[\p{L}\p{M}\p{N}]+/gu) || [];
// BM25 keyword ranking: works offline, with no embedding model.
function bm25(query, texts) {
  const docs = texts.map(words), avg = docs.reduce((a,d) => a + d.length, 0) / (docs.length || 1);
  const q = [...new Set(words(query))];
  const df = q.map(t => docs.filter(d => d.includes(t)).length);
  return docs.map(d => q.reduce((score, t, i) => {
    const f = d.filter(w => w === t).length;
    return f ? score + Math.log(1 + (docs.length - df[i] + .5) / (df[i] + .5)) * f * 2.2 / (f + 1.2 * (.25 + .75 * d.length / avg)) : score;
  }, 0));
}
function cosine(a, b) {
  let d = 0, x = 0, y = 0;
  for (let i = 0; i < a.length; i++) { d += a[i]*b[i]; x += a[i]*a[i]; y += b[i]*b[i]; }
  return d / (Math.sqrt(x*y) || 1);
}

function calculate(expr) {
  const t = String(expr).replace(/\s/g,'').match(/\d+\.?\d*|\.\d+|\*\*|[-+*/%^()]|./g) || [];
  let i = 0;
  const sum = () => { let v = term(); while (t[i]==='+'||t[i]==='-') v = t[i++]==='+' ? v + term() : v - term(); return v; };
  const term = () => { let v = unary(); while (['*','/','%'].includes(t[i])) { const o = t[i++], r = unary(); v = o==='*' ? v*r : o==='/' ? v/r : v%r; } return v; };
  const unary = () => t[i]==='-' ? (i++, -unary()) : power();
  const power = () => { const v = atom(); return (t[i]==='^'||t[i]==='**') ? (i++, v ** unary()) : v; };
  const atom = () => {
    if (t[i]==='(') { i++; const v = sum(); if (t[i++]!==')') throw Error('Missing )'); return v; }
    const v = Number(t[i++]); if (Number.isNaN(v)) throw Error('Bad expression'); return v;
  };
  const v = sum(); if (i !== t.length) throw Error('Bad expression'); return v;
}

// messages: [{role:'user'|'assistant', content, images?:[dataURL]}]
function buildRequest(cfg, system, messages, temperature) {
  const type = PROVIDERS[cfg.provider].type, base = cfg.url.replace(/\/+$/,'');
  const headers = {'Content-Type':'application/json'};
  const split = d => ({mime: d.slice(5, d.indexOf(';')), data: d.slice(d.indexOf(',') + 1)});
  if (type === 'anthropic') {
    headers['x-api-key'] = cfg.key; headers['anthropic-version'] = '2023-06-01';
    return {url: base + '/messages', headers, body: {model: cfg.model, max_tokens: 4096, system, stream: true,
      temperature: Math.min(temperature, 1),
      messages: messages.map(m => ({role: m.role, content: m.images?.length ? [...m.images.map(d => ({type:'image', source:{type:'base64', media_type:split(d).mime, data:split(d).data}})), {type:'text', text:m.content || ' '}] : m.content}))}};
  }
  if (type === 'gemini') {
    headers['x-goog-api-key'] = cfg.key;
    return {url: base + '/models/' + encodeURIComponent(cfg.model) + ':streamGenerateContent?alt=sse', headers, body: {
      systemInstruction: {parts:[{text: system}]}, generationConfig: {temperature},
      contents: messages.map(m => ({role: m.role === 'assistant' ? 'model' : 'user', parts: [{text: m.content}, ...(m.images || []).map(d => ({inlineData:{mimeType:split(d).mime, data:split(d).data}}))]}))}};
  }
  if (cfg.key) headers.Authorization = 'Bearer ' + cfg.key;
  return {url: base + '/chat/completions', headers, body: {model: cfg.model, stream: true, temperature,
    messages: [{role:'system', content: system}, ...messages.map(m => ({role: m.role, content: m.images?.length ? [{type:'text', text:m.content}, ...m.images.map(d => ({type:'image_url', image_url:{url:d}}))] : m.content}))]}};
}
// Small on-device models have a short context window, so keep the prompt within a character budget.
function fitLocal(system, messages, budget = 9000) {
  const list = messages.map(m => ({role: m.role, content: m.content}));
  const last = list[list.length - 1];
  last.content = last.content.slice(0, budget / 2);
  system = system.slice(0, budget - last.content.length);
  const size = () => system.length + list.reduce((n, m) => n + m.content.length, 0);
  while (list.length > 1 && (size() > budget || list[0].role !== 'user')) list.shift();
  return {system, messages: list};
}
// Strip formatting so the reply sounds natural when read aloud.
function speakable(text) {
  return String(text).replace(/<tool>[\s\S]*?(<\/tool>|$)/g, ' ').replace(/```[\s\S]*?(```|$)/g, ' Code is shown on screen. ')
    .replace(/\[([^\]]+)\]\([^)]*\)/g, '$1').replace(/https?:\/\/\S+/g, 'link')
    .replace(/^\s*[-*]\s+/gm, '').replace(/[*_#`|>]+/g, ' ').replace(/\s+/g, ' ').trim();
}
function deltaText(j) {
  if (j.error) throw Error(j.error.message || JSON.stringify(j.error));
  return j.choices?.[0]?.delta?.content ?? j.choices?.[0]?.message?.content
    ?? (j.type === 'content_block_delta' ? j.delta?.text : null)
    ?? j.candidates?.[0]?.content?.parts?.filter(p => !p.thought).map(p => p.text || '').join('') ?? '';
}
function parseTool(text) {
  // Models vary: {"name":..,"args":..}, name,{..}, name {..} or name({..}), sometimes unclosed.
  const m = text.match(/<tool>([\s\S]*?)(?:<\/tool>|$)/);
  if (!m) return null;
  const body = m[1].trim().replace(/^```(?:json)?\s*/, '').replace(/\s*```$/, '');
  const call = body.match(/^([a-z_]+)\s*[,:(]?\s*(\{[\s\S]*\})?\s*\)?$/);
  // Models often put real line breaks inside JSON strings when writing files.
  const fix = s => s.replace(/"(?:\\.|[^"\\])*"/g, q => q.replace(/\n/g, '\\n').replace(/\r/g, '\\r').replace(/\t/g, '\\t'));
  try {
    if (call) return {name: call[1], args: call[2] ? JSON.parse(fix(call[2])) : {}};
    const j = JSON.parse(fix(body));
    return j.name ? {name: j.name, args: j.args || j.arguments || j.parameters || {}} : null;
  } catch { return null; }
}
function isPublicUrl(u) {
  try {
    const x = new URL(u), h = x.hostname.replace(/\.$/,'');
    return /^https?:$/.test(x.protocol) && h.includes('.') && !h.startsWith('[') && !/\.(local|lan|internal|home)$/.test(h)
      && !/^(0\.|10\.|127\.|169\.254\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.)/.test(h);
  } catch { return false; }
}
if (typeof module !== 'undefined') module.exports = {PROVIDERS, esc, markdown, chunk, bm25, cosine, calculate, fitLocal, speakable, buildRequest, deltaText, parseTool, isPublicUrl};
