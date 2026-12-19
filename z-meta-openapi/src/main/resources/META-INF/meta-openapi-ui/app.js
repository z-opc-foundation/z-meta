/* z-meta 自研 OpenAPI 文档 UI 引擎 —— 零第三方依赖，交互向 Knife4j 对齐。
 * 支持 OpenAPI 3.0 / 3.1 与 Swagger 2.0。 */
(function () {
  'use strict';

  var state = {
    spec: null,
    specUrl: '',
    operations: [],
    activeKey: '',
    view: 'overview',
    filter: '',
    methodFilter: '',
    collapsedTags: {},
    modelsFilter: '',
    auth: loadAuth(),
    tryOpen: false,
    lastResp: null,
    asset: null,
    assetLoading: false,
    assetError: '',
    assetFilter: { repo: '', method: '', tag: '', keyword: '' },
    assetModelKeyword: '',
    assetEpLimit: 300,
    assetModelLimit: 300,
    assetHistoryOpen: false,
    assetHistory: null,
    assetHistoryError: '',
    assetDiff: null,
    assetSecurityOpen: false,
    assetSecurity: null,
    assetSecurityError: '',
    assetsEnabled: true,
    globalParams: loadGlobalParams(),
    lang: (function () { try { return localStorage.getItem('zmeta_openapi_lang') || 'zh'; } catch (e) { return 'zh'; } })()
  };

  function $(id) { return document.getElementById(id); }
  function esc(v) {
    return String(v == null ? '' : v)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
  }
  function L(zh, en) { return state.lang === 'en' ? en : zh; }
  function safeJson(obj) {
    try { return JSON.stringify(obj, null, 2); } catch (e) { return String(obj); }
  }
  function loadAuth() {
    try { return JSON.parse(localStorage.getItem('zmeta_openapi_auth') || '{}') || {}; }
    catch (e) { return {}; }
  }
  function saveAuth() {
    try { localStorage.setItem('zmeta_openapi_auth', JSON.stringify(state.auth)); } catch (e) { /* ignore */ }
  }
  function loadGlobalParams() {
    try { return localStorage.getItem('zmeta_openapi_global_params') || ''; } catch (e) { return ''; }
  }
  function parseGlobalParams() {
    var out = [];
    String(state.globalParams || '').split(/\r?\n/).forEach(function (line) {
      var s = line.trim();
      if (!s || s.charAt(0) === '#') { return; }
      var loc = 'header', rest = s;
      var m = s.match(/^(header|query|cookie)\s*:\s*(.*)$/i);
      if (m) { loc = m[1].toLowerCase(); rest = m[2]; }
      var i = rest.indexOf(':');
      if (i <= 0) { return; }
      out.push({ location: loc, name: rest.slice(0, i).trim(), value: rest.slice(i + 1).trim() });
    });
    return out;
  }
  function loadDebugHistory() {
    try { var arr = JSON.parse(localStorage.getItem('zmeta_openapi_debug_history') || '[]'); return Array.isArray(arr) ? arr : []; }
    catch (e) { return []; }
  }
  function pushDebugHistory(entry) {
    var arr = loadDebugHistory();
    arr.unshift(entry);
    if (arr.length > 30) { arr = arr.slice(0, 30); }
    try { localStorage.setItem('zmeta_openapi_debug_history', JSON.stringify(arr)); } catch (e) { /* ignore */ }
  }
  var toastTimer = null;
  function showToast(msg) {
    var el = $('toast');
    if (!el) { return; }
    el.textContent = msg;
    el.classList.remove('hidden');
    if (toastTimer) { clearTimeout(toastTimer); }
    toastTimer = setTimeout(function () { el.classList.add('hidden'); }, 1800);
  }
  function copyText(text) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(function () { showToast('已复制'); }, function () { fallbackCopy(text); });
    } else {
      fallbackCopy(text);
    }
  }
  function fallbackCopy(text) {
    try {
      var ta = document.createElement('textarea');
      ta.value = text;
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      document.execCommand('copy');
      document.body.removeChild(ta);
      showToast('已复制');
    } catch (e) {
      showToast('复制失败');
    }
  }

  /* ---------- spec loading / normalization ---------- */

  function defaultSpecUrl() {
    var qs = new URLSearchParams(location.search);
    if (qs.get('url')) { return qs.get('url'); }
    return new URL('../openapi.json', location.href).toString();
  }

  function parseYaml(text) {
    var rawLines = String(text || '').replace(/\r/g, '').split('\n');
    var lines = [];
    rawLines.forEach(function (line, idx) {
      if (!line.trim() || /^\s*#/.test(line) || /^\s*---\s*$/.test(line) || /^\.\.\.\s*$/.test(line)) { return; }
      lines.push({ indent: line.match(/^ */)[0].length, text: line.trim(), no: idx + 1 });
    });
    var pos = 0;
    function stripComment(s) {
      var inS = false, inD = false;
      for (var i = 0; i < s.length; i++) {
        var c = s.charAt(i);
        if (c === "'" && !inD) { inS = !inS; }
        else if (c === '"' && !inS && s.charAt(i - 1) !== '\\') { inD = !inD; }
        else if (c === '#' && !inS && !inD && (i === 0 || /\s/.test(s.charAt(i - 1)))) { return s.slice(0, i).trim(); }
      }
      return s.trim();
    }
    function parseScalar(v) {
      v = v.trim();
      if (v === '' || v === '~' || v === 'null' || v === 'Null') { return null; }
      if (v === 'true' || v === 'True') { return true; }
      if (v === 'false' || v === 'False') { return false; }
      if ((v.charAt(0) === '"' && v.charAt(v.length - 1) === '"') || (v.charAt(0) === "'" && v.charAt(v.length - 1) === "'")) {
        if (v.charAt(0) === '"') { try { return JSON.parse(v); } catch (e) { return v.slice(1, -1); } }
        return v.slice(1, -1).replace(/''/g, "'");
      }
      if (/^-?\d+(\.\d+)?([eE][+-]?\d+)?$/.test(v)) { return Number(v); }
      if ((v.charAt(0) === '[' && v.charAt(v.length - 1) === ']') || (v.charAt(0) === '{' && v.charAt(v.length - 1) === '}')) {
        try { return JSON.parse(v); } catch (e) { /* yaml flow fallback below */ }
      }
      return v;
    }
    function parseFlowScalar(v) {
      var parts = [], cur = '', quote = '';
      for (var i = 0; i < v.length; i++) {
        var c = v.charAt(i);
        if (quote) { cur += c; if (c === quote && v.charAt(i - 1) !== '\\') { quote = ''; } }
        else if (c === '"' || c === "'") { quote = c; cur += c; }
        else if (c === ',') { parts.push(cur); cur = ''; }
        else { cur += c; }
      }
      if (cur.trim() !== '') { parts.push(cur); }
      return parts.map(function (p) { return parseScalar(stripComment(p)); });
    }
    function parseValue(v) {
      v = stripComment(v);
      if ((v.charAt(0) === '[' && v.charAt(v.length - 1) === ']') || (v.charAt(0) === '{' && v.charAt(v.length - 1) === '}')) {
        try { return JSON.parse(v); } catch (e) {
          if (v.charAt(0) === '[') { return parseFlowScalar(v.slice(1, -1)); }
          var o = {};
          parseFlowScalar(v.slice(1, -1)).forEach(function (item) { if (item && typeof item === 'object') { Object.keys(item).forEach(function (k) { o[k] = item[k]; }); } });
          if (Object.keys(o).length) { return o; }
          var o2 = {};
          v.slice(1, -1).split(',').forEach(function (pair) {
            var idx = pair.indexOf(':');
            if (idx > 0) { o2[parseScalar(pair.slice(0, idx))] = parseScalar(pair.slice(idx + 1)); }
          });
          return o2;
        }
      }
      if (v === '|' || v === '>' || v === '|-' || v === '>-' || v === '|+' || v === '>+') {
        return v; // block scalar marker handled by caller through join fallback
      }
      return parseScalar(v);
    }
    function nextIndent() { return pos < lines.length ? lines[pos].indent : -1; }
    function parseBlock(minIndent) {
      if (pos >= lines.length || lines[pos].indent < minIndent) { return null; }
      var first = lines[pos];
      if (first.text.charAt(0) === '-' && (first.text === '-' || first.text.charAt(1) === ' ')) { return parseSeq(first.indent); }
      return parseMap(first.indent);
    }
    function parseMap(indent) {
      var obj = {};
      while (pos < lines.length && lines[pos].indent === indent) {
        var line = lines[pos];
        if (line.text.charAt(0) === '-' && (line.text === '-' || line.text.charAt(1) === ' ')) { break; }
        var t = line.text, ci = -1, q = '';
        for (var i = 0; i < t.length; i++) {
          var c = t.charAt(i);
          if (q) { if (c === q && t.charAt(i - 1) !== '\\') { q = ''; } continue; }
          if (c === '"' || c === "'") { q = c; continue; }
          if (c === ':' && (i === t.length - 1 || /\s/.test(t.charAt(i + 1)))) { ci = i; break; }
        }
        if (ci < 0) { throw new Error('YAML 解析失败（行 ' + line.no + '）：' + t); }
        var key = String(parseScalar(t.slice(0, ci)));
        var rest = t.slice(ci + 1).trim();
        pos++;
        if (rest === '|' || rest === '>' || rest === '|-' || rest === '>-' || rest === '|+' || rest === '>+') {
          var buf = [], base = null;
          while (pos < lines.length && lines[pos].indent > indent) {
            if (base == null) { base = lines[pos].indent; }
            buf.push(new Array(Math.max(0, lines[pos].indent - base) + 1).join(' ') + lines[pos].text);
            pos++;
          }
          obj[key] = rest.charAt(0) === '>' ? buf.join(' ') : buf.join('\n');
        } else if (rest === '') {
          if (pos < lines.length && (lines[pos].indent > indent || (lines[pos].indent === indent && (lines[pos].text === '-' || lines[pos].text.indexOf('- ') === 0)))) {
            obj[key] = parseBlock(Math.max(indent + 1, lines[pos].indent === indent ? indent : lines[pos].indent));
          } else { obj[key] = null; }
        } else {
          obj[key] = parseValue(rest);
        }
      }
      return obj;
    }
    function parseSeq(indent) {
      var arr = [];
      while (pos < lines.length && lines[pos].indent === indent && (lines[pos].text === '-' || lines[pos].text.indexOf('- ') === 0)) {
        var line = lines[pos];
        var rest = line.text === '-' ? '' : line.text.slice(2).trim();
        pos++;
        if (rest === '') {
          arr.push(pos < lines.length && lines[pos].indent > indent ? parseBlock(lines[pos].indent) : null);
        } else if (rest.indexOf(':') > 0 && !/^["'{[]/.test(rest) && /:\s|:$/.test(rest + ' ')) {
          var obj = {};
          var fakeIndent = indent + 2;
          var tmpLine = { indent: fakeIndent, text: rest, no: line.no };
          lines.splice(pos, 0, tmpLine);
          var mapObj = parseMap(fakeIndent);
          arr.push(mapObj);
        } else {
          arr.push(parseValue(rest));
        }
      }
      return arr;
    }
    var result = parseBlock(0);
    return result == null ? {} : result;
  }

  async function fetchSpec(url) {
    var res = await fetch(url, { headers: { 'Accept': 'application/json, application/yaml, text/yaml, */*' } });
    if (!res.ok) { throw new Error('加载失败 HTTP ' + res.status); }
    var text = await res.text();
    var trimmed = text.trim();
    if (trimmed.charAt(0) === '{' || trimmed.charAt(0) === '[') {
      try { return JSON.parse(text); } catch (e) { /* fall through to YAML */ }
    }
    try {
      return parseYaml(text);
    } catch (e) {
      throw new Error('文档不是合法 JSON/YAML：' + (e.message || String(e)));
    }
  }

  function normalizeSpec(raw) {
    if (!raw || typeof raw !== 'object') { throw new Error('空文档'); }
    var spec = raw;
    if (spec.swagger && String(spec.swagger).indexOf('2.') === 0) {
      spec = convertSwagger2(spec);
    }
    if (!spec.openapi) { spec.openapi = '3.x'; }
    if (!spec.paths) { spec.paths = {}; }
    if (!spec.components) { spec.components = {}; }
    if (!spec.components.schemas) { spec.components.schemas = {}; }
    if (!spec.components.securitySchemes) { spec.components.securitySchemes = {}; }
    if (!spec.info) { spec.info = {}; }
    return spec;
  }

  function convertSwagger2(s) {
    var out = {
      openapi: '3.0.0',
      info: s.info || {},
      servers: [],
      paths: {},
      components: { schemas: s.definitions || {}, securitySchemes: s.securityDefinitions || {} },
      tags: s.tags || [],
      security: s.security || undefined
    };
    if (s.host || s.basePath) {
      var scheme = (s.schemes && s.schemes[0]) || 'http';
      out.servers.push({ url: scheme + '://' + (s.host || location.host) + (s.basePath || '') });
    }
    if (out.components.securitySchemes) {
      Object.keys(out.components.securitySchemes).forEach(function (k) {
        var d = out.components.securitySchemes[k];
        if (!d) { return; }
        if (d.type === 'basic') { d.type = 'http'; d.scheme = 'basic'; }
        else if (d.type === 'oauth2') {
          d.type = 'oauth2';
          d.flows = d.flows || { implicit: { authorizationUrl: d.authorizationUrl || '', scopes: d.scopes || {}, tokenUrl: d.tokenUrl || '' } };
        }
      });
    }
    var globConsumes = s.consumes || ['application/json'];
    var methods = ['get', 'post', 'put', 'delete', 'patch', 'head', 'options'];
    Object.keys(s.paths || {}).forEach(function (p) {
      var item = s.paths[p];
      var newItem = {};
      methods.forEach(function (m) {
        if (!item[m]) { return; }
        var op = JSON.parse(JSON.stringify(item[m]));
        var params = op.parameters || [];
        var newParams = [];
        params.forEach(function (pr) {
          if (pr.in === 'body') {
            op.requestBody = {
              required: !!pr.required,
              description: pr.description,
              content: (op.consumes || globConsumes).reduce(function (acc, ct) {
                acc[ct] = { schema: pr.schema || {} };
                return acc;
              }, {})
            };
          } else if (pr.in === 'formData') {
            var isFile = pr.type === 'file';
            var formCt = isFile ? 'multipart/form-data' : 'application/x-www-form-urlencoded';
            op.requestBody = op.requestBody || { content: {} };
            op.requestBody.content[formCt] = op.requestBody.content[formCt] || { schema: { type: 'object', properties: {} } };
            var rf = op.requestBody.content[formCt].schema;
            var fp = { type: isFile ? 'string' : (pr.type || 'string'), description: pr.description || '' };
            if (isFile) { fp.format = 'binary'; }
            if (pr.enum) { fp.enum = pr.enum; }
            rf.properties[pr.name] = fp;
            if (pr.required) { rf.required = (rf.required || []).concat(pr.name); }
          } else {
            newParams.push(pr);
          }
        });
        op.parameters = newParams;
        if (op.security === undefined && s.security) { op.security = s.security; }
        if (op.responses) {
          Object.keys(op.responses).forEach(function (code) {
            var r = op.responses[code];
            if (r.schema) {
              r.content = r.content || {};
              (op.produces || s.produces || ['application/json']).forEach(function (ct) {
                r.content[ct] = { schema: r.schema };
              });
              delete r.schema;
            }
          });
        }
        newItem[m] = op;
      });
      out.paths[p] = newItem;
    });
    return out;
  }

  /* ---------- schema helpers ---------- */

  function resolveRef(spec, ref) {
    if (!ref || ref.indexOf('#/') !== 0) { return null; }
    var parts = ref.slice(2).split('/');
    var cur = spec;
    for (var i = 0; i < parts.length; i++) {
      if (cur == null) { return null; }
      cur = cur[parts[i].replace(/~1/g, '/').replace(/~0/g, '~')];
    }
    return cur;
  }

  function schemaType(spec, schema) {
    if (!schema) { return 'any'; }
    if (schema.$ref) {
      var name = schema.$ref.split('/').pop();
      return name;
    }
    if (schema.enum) { return 'enum'; }
    if (schema.type === 'array') {
      return 'array<' + schemaType(spec, schema.items || {}) + '>';
    }
    if (schema.oneOf) { return 'oneOf'; }
    if (schema.anyOf) { return 'anyOf'; }
    if (schema.allOf) { return 'allOf'; }
    if (schema.type) {
      return schema.type + (schema.format ? '(' + schema.format + ')' : '');
    }
    if (schema.properties) { return 'object'; }
    return 'any';
  }

  function sampleFromSchema(spec, schema, depth, refSeen) {
    depth = depth || 0;
    refSeen = refSeen || {};
    if (!schema || depth > 6) { return null; }
    if (schema.$ref) {
      var refName = schema.$ref.split('/').pop();
      if (refSeen[refName]) { return {}; }
      var target = resolveRef(spec, schema.$ref);
      if (!target) { return {}; }
      var nextSeen = Object.assign({}, refSeen);
      nextSeen[refName] = true;
      return sampleFromSchema(spec, target, depth + 1, nextSeen);
    }
    if (schema.example !== undefined) { return schema.example; }
    if (schema.examples && schema.examples.length) { return schema.examples[0]; }
    if (schema.default !== undefined) { return schema.default; }
    if (schema.enum && schema.enum.length) { return schema.enum[0]; }
    if (schema.type === 'array') {
      return [sampleFromSchema(spec, schema.items || {}, depth + 1, refSeen)];
    }
    if (schema.properties) {
      var obj = {};
      Object.keys(schema.properties).forEach(function (k) {
        obj[k] = sampleFromSchema(spec, schema.properties[k], depth + 1, refSeen);
      });
      return obj;
    }
    if (schema.type === 'integer' || schema.type === 'number') { return 0; }
    if (schema.type === 'boolean') { return false; }
    if (schema.type === 'string') {
      if (schema.format === 'date-time') { return new Date().toISOString(); }
      if (schema.format === 'date') { return new Date().toISOString().slice(0, 10); }
      return '';
    }
    return null;
  }

  function renderSchemaTree(spec, schema, depth, seen) {
    depth = depth || 0; seen = seen || {};
    if (!schema) { return '<span class="muted">any</span>'; }
    if (depth > 6) { return '<span class="muted">…</span>'; }
    if (schema.$ref) {
      var refName = schema.$ref.split('/').pop();
      var resolved = resolveRef(spec, schema.$ref);
      var label = '<span class="schema-name">' + esc(refName) + '</span>';
      if (seen[refName]) { return label; }
      if (!resolved) { return label; }
      var nextSeen = Object.assign({}, seen);
      nextSeen[refName] = true;
      return label + renderSchemaTree(spec, resolved, depth, nextSeen);
    }
    var html = '';
    var base = '<span class="schema-type">' + esc(schemaType(spec, schema)) + '</span>';
    if (schema.nullable) { base += ' <span class="chip">nullable</span>'; }
    if (schema.readOnly) { base += ' <span class="chip">readOnly</span>'; }
    if (schema.writeOnly) { base += ' <span class="chip">writeOnly</span>'; }
    if (schema.description) { html += '<span class="muted small"> — ' + esc(schema.description) + '</span>'; }
    if (schema.enum) { html += ' <span class="chip">enum: ' + esc(schema.enum.join(' | ')) + '</span>'; }
    if (schema.default !== undefined) { html += ' <span class="chip">default: ' + esc(typeof schema.default === 'object' ? JSON.stringify(schema.default) : schema.default) + '</span>'; }
    if (schema.properties || (schema.additionalProperties && typeof schema.additionalProperties === 'object')) {
      var required = schema.required || [];
      html += '<div class="schema-tree">';
      Object.keys(schema.properties || {}).forEach(function (k) {
        var prop = schema.properties[k];
        html += '<div class="schema-prop"><span class="schema-name">' + esc(k) + '</span>';
        if (required.indexOf(k) >= 0) { html += '<span class="required">*</span>'; }
        html += ' ' + renderSchemaTree(spec, prop, depth + 1, seen);
        if (prop && prop['x-refModel']) { html += ' <span class="chip chip-accent">refModel: ' + esc(prop['x-refModel']) + '</span>'; }
        if (prop && prop['x-dictCode']) { html += ' <span class="chip chip-accent">dict: ' + esc(prop['x-dictCode']) + '</span>'; }
        html += '</div>';
      });
      if (schema.additionalProperties && typeof schema.additionalProperties === 'object') {
        html += '<div class="schema-prop"><span class="schema-name">[key]</span> ' +
          renderSchemaTree(spec, schema.additionalProperties, depth + 1, seen) + '</div>';
      }
      html += '</div>';
      return base + html;
    }
    if (schema.type === 'array') {
      return base + ' of ' + renderSchemaTree(spec, schema.items || {}, depth + 1, seen);
    }
    if (schema.oneOf || schema.anyOf || schema.allOf) {
      var arr = schema.oneOf || schema.anyOf || schema.allOf;
      return base + ' [ ' + arr.map(function (s) { return renderSchemaTree(spec, s, depth + 1, seen); }).join(' | ') + ' ]';
    }
    return base;
  }

  function highlightJson(text) {
    var pretty = text;
    try { pretty = JSON.stringify(JSON.parse(text), null, 2); } catch (e) { return esc(text); }
    var re = /("(?:\\u[a-fA-F0-9]{4}|\\[^u]|[^\\"])*"(?=\s*:)|"(?:\\u[a-fA-F0-9]{4}|\\[^u]|[^\\"])*"|\b(?:true|false|null)\b|-?\d+(?:\.\d+)?(?:[eE][+\-]?\d+)?)/g;
    var out = '';
    var last = 0;
    var m;
    while ((m = re.exec(pretty)) !== null) {
      out += esc(pretty.slice(last, m.index));
      var token = m[0];
      var cls = 'json-number';
      if (token.charAt(0) === '"') {
        cls = /^\s*:/.test(pretty.slice(re.lastIndex)) ? 'json-key' : 'json-string';
      } else if (token === 'true' || token === 'false') {
        cls = 'json-bool';
      } else if (token === 'null') {
        cls = 'json-null';
      }
      out += '<span class="' + cls + '">' + esc(token) + '</span>';
      last = re.lastIndex;
    }
    out += esc(pretty.slice(last));
    return out;
  }

  /* ---------- operations index ---------- */

  function buildOperations(spec) {
    var list = [];
    var methods = ['get', 'post', 'put', 'delete', 'patch', 'head', 'options', 'trace'];
    Object.keys(spec.paths).forEach(function (path) {
      var item = spec.paths[path];
      if (!item) { return; }
      methods.forEach(function (m) {
        var op = item[m];
        if (!op) { return; }
        var tags = (op.tags && op.tags.length) ? op.tags.slice() : ['default'];
        var id = op.operationId || (m + '_' + path);
        list.push({
          key: m + ' ' + path + ' ' + id,
          method: m,
          path: path,
          op: op,
          pathItem: item,
          tags: tags,
          id: id,
          summary: op.summary || '',
          deprecated: !!op.deprecated
        });
      });
    });
    return list;
  }

  function filteredOps() {
    var kw = state.filter.trim().toLowerCase();
    return state.operations.filter(function (o) {
      if (state.methodFilter && o.method.toUpperCase() !== state.methodFilter) { return false; }
      if (!kw) { return true; }
      return (o.path + ' ' + o.summary + ' ' + o.tags.join(' ') + ' ' + o.id).toLowerCase().indexOf(kw) >= 0;
    });
  }

  function allTagNames() {
    var map = {};
    state.operations.forEach(function (o) {
      o.tags.forEach(function (t) { map[t] = true; });
    });
    return Object.keys(map);
  }

  function renderNav() {
    var ops = filteredOps();
    var groups = {};
    var order = [];
    ops.forEach(function (o) {
      o.tags.forEach(function (t) {
        if (!groups[t]) { groups[t] = []; order.push(t); }
        groups[t].push(o);
      });
    });
    var nav = $('nav');
    var total = state.operations.length;
    var summary = $('nav-summary');
    if (summary) { summary.textContent = '匹配 ' + ops.length + ' / ' + total + ' 个接口'; }
    var mini = $('doc-count-mini');
    if (mini) { mini.textContent = total ? String(total) : ''; }
    var filtering = !!(state.filter.trim() || state.methodFilter);
    var toggleAll = $('toggle-all');
    if (toggleAll) {
      var allCollapsed = order.length > 0 && order.every(function (t) { return state.collapsedTags[t]; });
      toggleAll.textContent = allCollapsed ? '全部展开' : '全部收起';
    }
    if (!ops.length) {
      nav.innerHTML = '<div class="nav-empty">无匹配接口</div>';
      return;
    }
    var html = '';
    order.forEach(function (tag) {
      var collapsed = filtering ? false : !!state.collapsedTags[tag];
      html += '<div class="tag-group' + (collapsed ? ' collapsed' : '') + '">';
      html += '<div class="tag-title" data-tag="' + esc(tag) + '">' +
        '<span class="tag-name">' + esc(tag) + '</span>' +
        '<span class="tag-count"><span>' + groups[tag].length + '</span><span class="tag-chevron">▾</span></span></div>';
      html += '<div class="tag-ops">';
      groups[tag].forEach(function (o) {
        html += '<a class="op' + (state.view === 'op' && state.activeKey === o.key ? ' active' : '') + '" data-key="' + esc(o.key) + '">' +
          '<span class="badge ' + esc(o.method) + '">' + esc(o.method) + '</span>' +
          '<span class="op-main"><span class="path' + (o.deprecated ? ' deprecated' : '') + '">' + esc(o.path) + '</span>' +
          (o.summary ? '<span class="op-summary">' + esc(o.summary) + '</span>' : '') +
          '</span></a>';
      });
      html += '</div></div>';
    });
    nav.innerHTML = html;
    nav.querySelectorAll('.tag-title').forEach(function (el) {
      el.addEventListener('click', function () {
        var tag = el.getAttribute('data-tag');
        if (filtering) { return; }
        state.collapsedTags[tag] = !state.collapsedTags[tag];
        renderNav();
      });
    });
    nav.querySelectorAll('.op').forEach(function (el) {
      el.addEventListener('click', function () {
        selectOperation(el.getAttribute('data-key'), true);
      });
    });
    var active = nav.querySelector('.op.active');
    if (active && active.scrollIntoView) { active.scrollIntoView({ block: 'nearest' }); }
  }

  /* ---------- overview ---------- */

  function renderOverview() {
    var spec = state.spec;
    if (!spec) { return; }
    var info = spec.info || {};
    var schemas = Object.keys((spec.components && spec.components.schemas) || {});
    var tags = allTagNames();
    var methods = {};
    state.operations.forEach(function (o) { methods[o.method] = (methods[o.method] || 0) + 1; });
    var servers = spec.servers || [];
    var html = '<div class="overview-card">';
    html += '<div class="overview-head"><div>';
    html += '<h1 class="overview-title">' + esc(info.title || 'API 文档') + '</h1>';
    if (info.version) { html += '<div class="muted small" style="margin-top:6px">版本 ' + esc(info.version) + ' · ' + esc(spec.openapi) + '</div>'; }
    html += '</div></div>';
    if (info.description) { html += '<div class="overview-desc">' + esc(info.description) + '</div>'; }
    html += '<div class="overview-stats">';
    html += statCard(state.operations.length, '接口总数');
    html += statCard(tags.length, '分组');
    html += statCard(schemas.length, '数据模型');
    html += statCard(Object.keys(methods).length, '请求方法');
    html += '</div>';
    if (servers.length) {
      html += '<div class="overview-section"><div class="section-title">Servers</div><div class="kv-list">';
      servers.forEach(function (s) {
        html += '<div class="kv-key">' + esc(s.description || 'server') + '</div><div class="url-text">' + esc(s.url) + '</div>';
      });
      html += '</div></div>';
    }
    var tagDefs = {};
    (spec.tags || []).forEach(function (t) {
      if (t && t.name) { tagDefs[t.name] = t; }
    });
    html += '<div class="overview-section"><div class="section-title">接口分组</div><div class="tag-cards">';
    tags.forEach(function (t) {
      var count = state.operations.filter(function (o) { return o.tags.indexOf(t) >= 0; }).length;
      var desc = tagDefs[t] && tagDefs[t].description ? ' title="' + esc(tagDefs[t].description) + '"' : '';
      html += '<button class="tag-card" data-tag="' + esc(t) + '"' + desc + '><span>' + esc(t) + '</span><span class="count">' + count + '</span></button>';
    });
    if (!tags.length) { html += '<span class="muted">暂无接口</span>'; }
    html += '</div></div>';
    var describedTags = tags.filter(function (t) { return tagDefs[t] && tagDefs[t].description; });
    if (describedTags.length) {
      html += '<div class="overview-section"><div class="section-title">分组说明</div><div class="kv-list">';
      describedTags.forEach(function (t) {
        html += '<div class="kv-key">' + esc(t) + '</div><div>' + esc(tagDefs[t].description) + '</div>';
      });
      html += '</div></div>';
    }
    var contactHtml = '';
    if (info.contact && (info.contact.name || info.contact.email || info.contact.url)) {
      contactHtml += '<div class="kv-key">名称</div><div>' + esc(info.contact.name || '') + '</div>';
      if (info.contact.email) { contactHtml += '<div class="kv-key">邮箱</div><div>' + esc(info.contact.email) + '</div>'; }
      if (info.contact.url) { contactHtml += '<div class="kv-key">地址</div><div>' + esc(info.contact.url) + '</div>'; }
    }
    if (contactHtml) {
      html += '<div class="overview-section"><div class="section-title">联系信息</div><div class="kv-list">' + contactHtml + '</div></div>';
    }
    var license = info.license || {};
    var docKv = '';
    if (info.termsOfService) { docKv += '<div class="kv-key">服务条款</div><div>' + esc(info.termsOfService) + '</div>'; }
    if (license.name) { docKv += '<div class="kv-key">许可证</div><div>' + esc(license.name) + (license.url ? ' (' + esc(license.url) + ')' : '') + '</div>'; }
    if (spec.externalDocs && spec.externalDocs.url) {
      docKv += '<div class="kv-key">外部文档</div><div><a href="' + esc(spec.externalDocs.url) + '" target="_blank" rel="noopener">' + esc(spec.externalDocs.description || spec.externalDocs.url) + '</a></div>';
    }
    if (docKv) {
      html += '<div class="overview-section"><div class="section-title">文档信息</div><div class="kv-list">' + docKv + '</div></div>';
    }
    html += '<div class="overview-section"><div class="section-title">离线文档导出</div>' +
      '<div class="try-bar"><button class="btn btn-sm" data-doc-export="html" type="button">离线 HTML</button>' +
      '<button class="btn btn-sm" data-doc-export="md" type="button">Markdown</button>' +
      '<button class="btn btn-sm" data-doc-export="doc" type="button">Word (.doc)</button></div></div>';
    var hist = loadDebugHistory();
    html += '<div class="overview-section"><div class="section-title">调试历史</div>';
    if (!hist.length) { html += '<div class="muted small">暂无调试记录</div>'; }
    else {
      html += '<div class="try-bar" style="margin-bottom:8px"><button class="btn btn-sm" id="clear-debug-history" type="button">清空历史</button></div>';
      html += '<div class="kv-list">';
      hist.slice(0, 20).forEach(function (h) {
        var cls = h.status >= 200 && h.status < 400 ? 'post' : 'delete';
        html += '<div class="kv-key"><span class="badge ' + cls + '">' + esc(h.status || 'ERR') + '</span> ' + esc(h.method) + '</div>' +
          '<div><span class="url-text">' + esc(h.url) + '</span> <span class="muted small">' + esc(h.ms) + ' ms · ' + esc(h.at) + '</span></div>';
      });
      html += '</div>';
    }
    html += '</div></div>';
    $('detail').innerHTML = html;
    $('detail').querySelectorAll('[data-doc-export]').forEach(function (btn) {
      btn.addEventListener('click', function () { exportOfflineDoc(btn.getAttribute('data-doc-export')); });
    });
    var clearHist = $('clear-debug-history');
    if (clearHist) { clearHist.addEventListener('click', function () { try { localStorage.removeItem('zmeta_openapi_debug_history'); } catch (e) { /* ignore */ } renderOverview(); }); }
    $('detail').querySelectorAll('.tag-card').forEach(function (el) {
      el.addEventListener('click', function () {
        var tag = el.getAttribute('data-tag');
        state.filter = tag;
        $('filter').value = tag;
        renderNav();
        var first = state.operations.filter(function (o) { return o.tags.indexOf(tag) >= 0; })[0];
        if (first) { selectOperation(first.key, true); }
      });
    });
  }

  function exportOfflineDoc(format) {
    if (!state.spec) { return; }
    var info = state.spec.info || {};
    var lines = [];
    function mdEscape(v) { return String(v == null ? '' : v).replace(/\|/g, '\\|').replace(/\n/g, ' '); }
    state.operations.forEach(function (op) {
      lines.push('### ' + op.method + ' ' + op.path);
      if (op.summary) { lines.push('**' + mdEscape(op.summary) + '**'); }
      if (op.description) { lines.push(mdEscape(op.description)); }
      lines.push('');
      var params = (op.op.parameters || []);
      if (params.length) {
        lines.push('| 参数 | 位置 | 类型 | 必填 | 说明 |', '|---|---|---|---|---|');
        params.forEach(function (p) {
          var sc = p.schema || {};
          lines.push('| ' + mdEscape(p.name) + ' | ' + mdEscape(p['in']) + ' | ' + mdEscape(sc.type || '') + ' | ' + (p.required ? '是' : '否') + ' | ' + mdEscape(p.description || '') + ' |');
        });
        lines.push('');
      }
      if (op.op.requestBody) { lines.push('请求体：`' + Object.keys((op.op.requestBody.content || {})).join(', ') + '`'); lines.push(''); }
      lines.push('响应：' + Object.keys((op.op.responses || {})).join(', '));
      lines.push('');
    });
    var md = '# ' + (info.title || 'API 文档') + '\n\n' + (info.version ? '版本：' + info.version + '\n\n' : '') + (info.description || '') + '\n\n' + lines.join('\n');
    var ext = format === 'md' ? '.md' : (format === 'doc' ? '.doc' : '.html');
    var mime = format === 'md' ? 'text/markdown' : (format === 'doc' ? 'application/msword' : 'text/html');
    var content = md;
    if (format !== 'md') {
      var rows = state.operations.map(function (op) {
        var ps = (op.op.parameters || []).map(function (p) {
          return '<tr><td>' + esc(p.name) + '</td><td>' + esc(p['in']) + '</td><td>' + esc((p.schema || {}).type || '') + '</td><td>' + (p.required ? '是' : '否') + '</td><td>' + esc(p.description || '') + '</td></tr>';
        }).join('');
        return '<h3>' + esc(op.method + ' ' + op.path) + '</h3><p>' + esc(op.summary || '') + '</p><p>' + esc(op.description || '') + '</p>' +
          (ps ? '<table border="1" cellspacing="0" cellpadding="4"><tr><th>参数</th><th>位置</th><th>类型</th><th>必填</th><th>说明</th></tr>' + ps + '</table>' : '') +
          '<p>响应：' + esc(Object.keys(op.op.responses || {}).join(', ')) + '</p>';
      }).join('');
      content = '<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8"><title>' + esc(info.title || 'API 文档') + '</title>' +
        '<style>body{font-family:-apple-system,Segoe UI,Arial,sans-serif;max-width:1000px;margin:24px auto;padding:0 16px;line-height:1.55}code{background:#f3f4f6;padding:1px 4px}table{border-collapse:collapse;margin:8px 0}th,td{padding:4px 8px;text-align:left}</style>' +
        '</head><body><h1>' + esc(info.title || 'API 文档') + '</h1><p>版本：' + esc(info.version || '') + ' · ' + esc(state.spec.openapi || '') + '</p><p>' + esc(info.description || '') + '</p>' + rows + '</body></html>';
    }
    var blob = new Blob([content], { type: mime + ';charset=utf-8' });
    var a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = (info.title || 'openapi').replace(/[^\w\u4e00-\u9fa5.-]+/g, '_') + ext;
    document.body.appendChild(a); a.click();
    setTimeout(function () { URL.revokeObjectURL(a.href); a.remove(); }, 500);
    showToast('已导出离线文档');
  }

  function applyLang() {
    var en = state.lang === 'en';
    document.documentElement.lang = en ? 'en' : 'zh-CN';
    var map = {
      'load-spec': en ? 'Load' : '加载',
      'global-btn': en ? 'Global Params' : '全局参数',
      'auth-btn': en ? 'Authorize' : 'Authorize',
      'models-btn': en ? 'Models' : 'Models',
      'lang-btn': en ? '中文' : 'EN',
      'assets-btn': en ? 'Assets' : '资产归纳',
      'toggle-all': en ? 'Collapse all' : '全部收起'
    };
    Object.keys(map).forEach(function (id) { var el = $(id); if (el) { el.textContent = map[id]; } });
    var filter = $('filter');
    if (filter) { filter.placeholder = en ? 'Search path / tag / summary ( / )' : '搜索接口 / Tag / 路径 ( / )'; }
    var homeSpan = document.querySelector('#home-btn span:nth-of-type(2)');
    if (homeSpan) { homeSpan.textContent = en ? 'Overview' : '文档说明'; }
    document.title = ((state.spec && state.spec.info.title) || 'API Docs') + (en ? ' - API Docs' : ' - API 文档');
  }

  function statCard(value, label) {
    return '<div class="stat-card"><div class="stat-value">' + esc(value) + '</div><div class="stat-label">' + esc(label) + '</div></div>';
  }

  /* ---------- auth ---------- */

  function securitySchemes() {
    return (state.spec && state.spec.components && state.spec.components.securitySchemes) || {};
  }

  function renderAuth() {
    var schemes = securitySchemes();
    var names = Object.keys(schemes);
    var body = $('auth-body');
    if (!names.length) {
      body.innerHTML = '<div class="muted">当前文档没有声明 components.securitySchemes。可手动填写全局 Bearer Token：</div>' +
        '<div class="auth-row"><label>Bearer Token</label><input id="auth-manual-bearer" class="param-input" value="' + esc(state.auth.manualBearer || '') + '"/></div>';
      return;
    }
    var html = '';
    names.forEach(function (name) {
      var s = schemes[name];
      var type = s.type || '';
      html += '<div class="model-card"><div class="model-name">' + esc(name) + ' <span class="chip">' + esc(type) + '</span></div>';
      if (type === 'http' || s.scheme === 'bearer' || s.scheme === 'basic') {
        var val = (state.auth[name] && state.auth[name].value) || '';
        html += '<div class="auth-row"><label>' + esc(s.scheme || 'http') + ' 凭据</label><input class="param-input auth-input" data-name="' + esc(name) + '" data-kind="http" value="' + esc(val) + '" placeholder="' + (s.scheme === 'basic' ? 'base64(user:pass) 或 user:pass' : 'Token') + '"/></div>';
      } else if (type === 'apiKey') {
        var val2 = (state.auth[name] && state.auth[name].value) || '';
        html += '<div class="auth-row"><label>' + esc(s['in'] || 'header') + ': ' + esc(s.name || '') + '</label><input class="param-input auth-input" data-name="' + esc(name) + '" data-kind="apiKey" value="' + esc(val2) + '"/></div>';
      } else if (type === 'oauth2' || type === 'openIdConnect' || type === 'openidconnect') {
        var val3 = (state.auth[name] && state.auth[name].value) || '';
        html += '<div class="auth-row"><label>Access Token</label><input class="param-input auth-input" data-name="' + esc(name) + '" data-kind="oauth2" value="' + esc(val3) + '" placeholder="粘贴 Access Token（将作为 Bearer 发送）"/></div>';
        var flows = s.flows || {};
        if (flows.authorizationCode || flows.implicit) {
          html += '<div class="auth-row"><button class="btn btn-sm" type="button" data-oauth-authorize="' + esc(name) + '">浏览器授权 (OAuth2)</button></div>';
        }
      } else {
        html += '<div class="muted small">暂不支持自动注入的类型：' + esc(type) + '</div>';
      }
      html += '</div>';
    });
    html += '<div class="auth-row"><label>手动 Bearer Token</label><input id="auth-manual-bearer" class="param-input" value="' + esc(state.auth.manualBearer || '') + '"/></div>';
    body.innerHTML = html;
  }

  function base64Url(buf) {
    var bytes = new Uint8Array(buf), bin = '';
    for (var i = 0; i < bytes.length; i++) { bin += String.fromCharCode(bytes[i]); }
    return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  }
  async function startOAuth(name) {
    var scheme = securitySchemes()[name] || {};
    var flows = scheme.flows || {};
    var flow = flows.authorizationCode || flows.implicit;
    if (!flow) { showToast('未配置授权码/隐式流程'); return; }
    var redirectUri = location.origin + location.pathname;
    var clientId = window.prompt('OAuth2 Client ID', localStorage.getItem('zmeta_oauth_client_' + name) || '');
    if (clientId === null) { return; }
    try { localStorage.setItem('zmeta_oauth_client_' + name, clientId); } catch (e) { /* ignore */ }
    var stateVal = Math.random().toString(36).slice(2);
    var params = new URLSearchParams({ client_id: clientId, redirect_uri: redirectUri, response_type: flows.implicit ? 'token' : 'code', state: stateVal });
    if (flow.scopes && Object.keys(flow.scopes).length) { params.set('scope', Object.keys(flow.scopes).join(' ')); }
    var popup = window.open(flow.authorizationUrl + (flow.authorizationUrl.indexOf('?') >= 0 ? '&' : '?') + params.toString(), 'zmeta_oauth', 'width=560,height=680');
    if (!popup) { showToast('弹窗被拦截，请允许弹窗'); return; }
    var timer = setInterval(async function () {
      try {
        if (popup.closed) { clearInterval(timer); return; }
        if (popup.location.origin !== location.origin) { return; }
        var url = popup.location.href;
        var ret = new URL(url);
        var hash = new URLSearchParams((ret.hash || '').replace(/^#/, ''));
        var token = hash.get('access_token') || ret.searchParams.get('access_token');
        var code = ret.searchParams.get('code');
        clearInterval(timer);
        popup.close();
        if (token) { saveOAuthToken(name, token); return; }
        if (code) {
          var secret = window.prompt('Client Secret（公共客户端可留空）', '') || '';
          var body = new URLSearchParams({ grant_type: 'authorization_code', code: code, redirect_uri: redirectUri, client_id: clientId });
          if (secret) { body.set('client_secret', secret); }
          var headers = { 'Content-Type': 'application/x-www-form-urlencoded' };
          if (!secret) { /* PKCE not requested; public clients may still allow */ }
          var res = await fetch(flow.tokenUrl, { method: 'POST', headers: headers, body: body.toString() });
          var data = await res.json();
          if (!res.ok || !data.access_token) { throw new Error(data.error_description || data.error || ('token HTTP ' + res.status)); }
          saveOAuthToken(name, data.access_token);
        }
      } catch (e) {
        if (popup.closed) { clearInterval(timer); return; }
        if (String(e.name) !== 'SecurityError' && String(e.message).indexOf('cross-origin') < 0) {
          clearInterval(timer); try { popup.close(); } catch (x) { /* ignore */ }
          showToast('OAuth2 授权失败：' + (e.message || e));
        }
      }
    }, 500);
  }
  function saveOAuthToken(name, token) {
    var inp = document.querySelector('.auth-input[data-name="' + name + '"]');
    if (inp) { inp.value = token; }
    state.auth[name] = { kind: 'oauth2', value: token };
    saveAuth();
    showToast('OAuth2 授权成功，已写入 Access Token');
  }

  function applyAuthFromModal() {
    var next = {};
    document.querySelectorAll('.auth-input').forEach(function (inp) {
      var name = inp.getAttribute('data-name');
      var kind = inp.getAttribute('data-kind');
      if (inp.value) { next[name] = { kind: kind, value: inp.value }; }
    });
    var manual = $('auth-manual-bearer');
    if (manual && manual.value) { next.manualBearer = manual.value; }
    state.auth = next;
    saveAuth();
    closeModal();
    showToast('认证信息已应用');
  }

  function applyAuthToRequest(headers, urlObj, opSecurity) {
    var schemes = securitySchemes();
    var required = opSecurity || (state.spec && state.spec.security) || [];
    var applied = false;
    function applyScheme(name) {
      var entry = state.auth[name];
      if (!entry || !entry.value) { return false; }
      var s = schemes[name] || {};
      if (s.type === 'apiKey') {
        if (s['in'] === 'query') { urlObj.searchParams.set(s.name, entry.value); }
        else if (s['in'] === 'cookie') {
          var prefix = headers['Cookie'] || headers['cookie'] || '';
          headers['Cookie'] = (prefix ? prefix + '; ' : '') + (s.name || name) + '=' + entry.value;
        } else { headers[s.name || name] = entry.value; }
        return true;
      }
      if (s.type === 'http') {
        if (s.scheme === 'basic') {
          var raw = entry.value;
          var enc = raw.indexOf(':') >= 0 ? btoa(raw) : raw;
          headers['Authorization'] = 'Basic ' + enc;
        } else {
          headers['Authorization'] = 'Bearer ' + entry.value.replace(/^Bearer\s+/i, '');
        }
        return true;
      }
      if (s.type === 'oauth2' || s.type === 'openIdConnect' || s.type === 'openidconnect') {
        headers['Authorization'] = 'Bearer ' + entry.value.replace(/^Bearer\s+/i, '');
        return true;
      }
      return false;
    }
    if (required && required.length) {
      for (var i = 0; i < required.length && !applied; i++) {
        var names = Object.keys(required[i] || {});
        if (!names.length) { continue; }
        var ready = true;
        for (var j = 0; j < names.length; j++) {
          if (!state.auth[names[j]] || !state.auth[names[j]].value) { ready = false; break; }
        }
        if (!ready) { continue; }
        for (var k = 0; k < names.length; k++) { applyScheme(names[k]); }
        applied = true;
      }
    }
    if (!applied) {
      Object.keys(schemes).forEach(function (n) { if (!applied && applyScheme(n)) { applied = true; } });
    }
    if (!applied && state.auth.manualBearer) {
      headers['Authorization'] = 'Bearer ' + state.auth.manualBearer.replace(/^Bearer\s+/i, '');
    }
  }

  function openModal() { renderAuth(); $('auth-modal').classList.remove('hidden'); }
  function closeModal() { $('auth-modal').classList.add('hidden'); }

  /* ---------- models ---------- */

  function renderModels() {
    var panel = $('models-panel');
    if (state.view !== 'models') {
      panel.classList.add('hidden');
      $('detail').classList.remove('hidden');
      return;
    }
    $('detail').classList.add('hidden');
    var schemas = (state.spec && state.spec.components && state.spec.components.schemas) || {};
    var kw = state.modelsFilter.trim().toLowerCase();
    var names = Object.keys(schemas).filter(function (n) {
      if (!kw) { return true; }
      return (n + ' ' + (schemas[n].description || '')).toLowerCase().indexOf(kw) >= 0;
    });
    var html = '<div class="panel-head"><div class="section-title" style="margin:0">Models (' + names.length + ')</div>' +
      '<input id="models-filter" class="param-input" style="max-width:240px" placeholder="搜索模型" value="' + esc(state.modelsFilter) + '"/></div>';
    if (!names.length) { html += '<div class="muted">没有匹配的模型。</div>'; }
    names.forEach(function (name) {
      var s = schemas[name] || {};
      html += '<div class="model-card"><div class="model-name">' + esc(name) + '</div>';
      if (s.description) { html += '<div class="muted small">' + esc(s.description) + '</div>'; }
      if (s['x-module']) { html += '<div class="meta-row"><span class="chip">module: ' + esc(s['x-module']) + '</span></div>'; }
      html += '<div style="margin-top:6px">' + renderSchemaTree(state.spec, s, 0, {}) + '</div></div>';
    });
    panel.innerHTML = html;
    panel.classList.remove('hidden');
    var filterEl = $('models-filter');
    if (filterEl) {
      filterEl.addEventListener('input', function (e) {
        state.modelsFilter = e.target.value || '';
        renderModels();
        var again = $('models-filter');
        if (again) { again.focus(); again.setSelectionRange(again.value.length, again.value.length); }
      });
    }
  }

  /* ---------- operation detail ---------- */

  function findOperation(key) {
    for (var i = 0; i < state.operations.length; i++) {
      if (state.operations[i].key === key) { return state.operations[i]; }
    }
    return null;
  }

  function defaultServer() {
    var servers = state.spec && state.spec.servers ? state.spec.servers : [];
    if (servers.length && servers[0].url) {
      return substituteServerVars(servers[0].url, servers[0].variables || {});
    }
    return location.origin;
  }

  function substituteServerVars(url, vars) {
    return String(url).replace(/\{([^}]+)\}/g, function (all, name) {
      var v = vars[name];
      return v && v.default !== undefined ? v.default : all;
    });
  }

  var PARAM_GROUPS = [
    ['path', 'Path 参数'],
    ['query', 'Query 参数'],
    ['header', 'Header 参数'],
    ['cookie', 'Cookie 参数']
  ];

  function groupedParameters(item) {
    var spec = state.spec;
    var merged = [];
    var index = {};
    function add(p) {
      if (!p) { return; }
      if (p.$ref) {
        var resolved = resolveRef(spec, p.$ref);
        if (resolved) { p = resolved; }
      }
      if (!p || !p.name) { return; }
      var id = (p.in || 'query') + ':' + p.name;
      if (index[id] !== undefined) {
        merged[index[id]] = p;
      } else {
        index[id] = merged.length;
        merged.push(p);
      }
    }
    var itemParams = (item.pathItem && item.pathItem.parameters) || [];
    itemParams.forEach(add);
    ((item.op && item.op.parameters) || []).forEach(add);
    var result = {};
    merged.forEach(function (p) {
      var loc = p.in || 'query';
      if (!result[loc]) { result[loc] = []; }
      result[loc].push(p);
    });
    return result;
  }

  function paramConstraints(schema) {
    if (!schema) { return ''; }
    var parts = [];
    if (schema.default !== undefined) { parts.push('default: ' + schema.default); }
    if (schema.minimum !== undefined) { parts.push('min: ' + schema.minimum); }
    if (schema.maximum !== undefined) { parts.push('max: ' + schema.maximum); }
    if (schema.minLength !== undefined) { parts.push('minLength: ' + schema.minLength); }
    if (schema.maxLength !== undefined) { parts.push('maxLength: ' + schema.maxLength); }
    if (schema.pattern) { parts.push('pattern: ' + schema.pattern); }
    if (!parts.length) { return ''; }
    return ' <span class="muted small">(' + esc(parts.join(', ')) + ')</span>';
  }

  function paramInput(p, spec, schema) {
    var isArray = schema.type === 'array' || !!schema.items;
    var isObject = schema.type === 'object';
    var placeholder = p.example !== undefined ? String(p.example)
      : (schema.example !== undefined ? String(schema.example)
        : (schema.default !== undefined ? String(schema.default) : ''));
    if (isArray) { placeholder = placeholder || '多个值用逗号分隔'; }
    if (isObject) { placeholder = placeholder || '{"key":"value"}'; }
    var attrs = 'class="param-input param-value" data-in="' + esc(p.in) + '" data-name="' + esc(p.name) + '"'
      + (isArray ? ' data-array="1"' : '') + (isObject ? ' data-object="1"' : '');
    if (schema.enum) {
      return '<select ' + attrs + '><option value="">--</option>' +
        schema.enum.map(function (v) { return '<option value="' + esc(v) + '">' + esc(v) + '</option>'; }).join('') + '</select>';
    }
    if (schema.type === 'boolean') {
      return '<select ' + attrs + '><option value="">--</option><option value="true">true</option><option value="false">false</option></select>';
    }
    return '<input ' + attrs + ' value="' + esc(placeholder) + '" placeholder="' + esc(placeholder) + '"/>';
  }

  function formBodyEditorHtml(spec, ct, schema) {
    var sc = schema || {};
    if (sc.$ref) { var r = resolveRef(spec, sc.$ref); if (r) sc = r; }
    var props = sc.properties || {};
    var required = sc.required || [];
    var html = '<div class="rb-form" data-ct="' + esc(ct) + '">';
    Object.keys(props).forEach(function (name) {
      var p = props[name] || {};
      if (p.$ref) { var rp = resolveRef(spec, p.$ref); if (rp) p = rp; }
      var label = name + (required.indexOf(name) >= 0 ? ' *' : '');
      var attrs = 'class="param-input rb-field" data-field="' + esc(name) + '"';
      var isFile = p.format === 'binary' || p.format === 'byte' || p.type === 'file';
      html += '<div class="rb-form-row"><label class="try-field-label">' + esc(label)
        + (p.description ? ' <span class="muted small">(' + esc(p.description) + ')</span>' : '') + '</label>';
      if (isFile) {
        html += '<input type="file" class="rb-field-file" data-field="' + esc(name) + '"/>';
      } else if (p.enum) {
        html += '<select ' + attrs + '><option value="">--</option>' + p.enum.map(function (v) {
          return '<option value="' + esc(v) + '">' + esc(v) + '</option>';
        }).join('') + '</select>';
      } else if (p.type === 'boolean') {
        html += '<select ' + attrs + '><option value="">--</option><option value="true">true</option><option value="false">false</option></select>';
      } else {
        var ph = p.example !== undefined ? String(p.example) : (p.default !== undefined ? String(p.default) : '');
        html += '<input ' + attrs + ' value="' + esc(ph) + '" placeholder="' + esc(ph) + '"/>';
      }
      html += '</div>';
    });
    html += '<div class="muted small">multipart / 表单请求体将按字段名发送' + (required.length ? '，* 为必填' : '') + '。</div></div>';
    return html;
  }

  function renderResponses(op) {
    var responses = op.responses || {};
    var codes = Object.keys(responses);
    if (!codes.length) { return '<div class="muted">文档未声明响应。</div>'; }
    var html = '';
    codes.forEach(function (code) {
      var r = responses[code] || {};
      var content = r.content || {};
      var cts = Object.keys(content);
      var blocks = [];
      if (cts.length) {
        cts.forEach(function (ct) {
          var media = content[ct] || {};
          var mSchema = media.schema || null;
          var mSample = media.example;
          if (mSample === undefined && media.examples && typeof media.examples === 'object') {
            var exNames = Object.keys(media.examples);
            if (exNames.length) {
              var firstEx = media.examples[exNames[0]] || {};
              mSample = firstEx.value !== undefined ? firstEx.value : mSample;
            }
          }
          if (mSample === undefined && mSchema) { mSample = sampleFromSchema(state.spec, mSchema, 0, {}); }
          blocks.push({ ct: ct, schema: mSchema, sample: mSample });
        });
      } else if (r.schema) {
        blocks.push({ ct: '', schema: r.schema, sample: sampleFromSchema(state.spec, r.schema, 0, {}) });
      }
      html += '<div class="response-card"><div class="response-head">' +
        '<span class="response-code">' + esc(code) + '</span>' +
        '<span class="muted small">' + esc(r.description || '') + '</span>' +
        cts.map(function (c) { return '<span class="chip">' + esc(c) + '</span>'; }).join('') +
        '</div><div class="response-body">';
      if (r.headers && Object.keys(r.headers).length) {
        html += '<div class="sub-title">Response Headers</div><table><thead><tr><th>名称</th><th>类型</th><th>说明</th></tr></thead><tbody>';
        Object.keys(r.headers).forEach(function (hn) {
          var hp = r.headers[hn] || {};
          if (hp.$ref) {
            var hpr = resolveRef(state.spec, hp.$ref);
            if (hpr) { hp = hpr; }
          }
          html += '<tr><td><span class="param-name">' + esc(hn) + '</span></td><td><span class="param-type">' + esc(schemaType(state.spec, hp.schema || {})) + '</span></td><td>' + esc(hp.description || '') + '</td></tr>';
        });
        html += '</tbody></table>';
      }
      blocks.forEach(function (b) {
        if (b.ct && blocks.length > 1) { html += '<div class="sub-title">' + esc(b.ct) + '</div>'; }
        if (b.schema) {
          html += '<details class="collapsible" open><summary>Schema</summary><div class="collapsible-body">' + renderSchemaTree(state.spec, b.schema, 0, {}) + '</div></details>';
        }
        if (b.sample !== null && b.sample !== undefined) {
          html += '<details class="collapsible"><summary>Example</summary><div class="collapsible-body"><pre class="code">' + highlightJson(typeof b.sample === 'string' ? b.sample : safeJson(b.sample)) + '</pre></div></details>';
        }
      });
      if (!blocks.length && r.description) { html += '<div class="muted small">' + esc(r.description) + '</div>'; }
      html += '</div></div>';
    });
    return html;
  }

  function renderOperationDetail(item) {
    var spec = state.spec;
    var op = item.op;
    var server = defaultServer();
    var fullUrl = server.replace(/\/$/, '') + item.path;
    var html = '<div class="op-card">';
    html += '<div class="breadcrumb"><a id="crumb-home">文档说明</a><span>/</span><span>' + esc(item.tags[0] || 'default') + '</span>' +
      (item.summary ? '<span>/</span><span>' + esc(item.summary) + '</span>' : '') + '</div>';
    html += '<div class="op-head"><span class="badge ' + esc(item.method) + '">' + esc(item.method) + '</span>' +
      '<span class="op-path">' + esc(item.path) + '</span>' +
      (op.deprecated ? '<span class="chip chip-danger">deprecated</span>' : '') + '</div>';
    if (op.summary) { html += '<div class="op-summary">' + esc(op.summary) + '</div>'; }
    if (op.description) { html += '<div class="op-desc">' + esc(op.description) + '</div>'; }
    html += '<div class="meta-row">';
    (item.tags || []).forEach(function (t) { html += '<span class="chip chip-accent">' + esc(t) + '</span>'; });
    if (op.operationId) { html += '<span class="chip">operationId: ' + esc(op.operationId) + '</span>'; }
    var secReqs = op.security !== undefined ? op.security : (spec.security || []);
    var secNames = [];
    (secReqs || []).forEach(function (req) {
      Object.keys(req || {}).forEach(function (n) { if (secNames.indexOf(n) < 0) { secNames.push(n); } });
    });
    if (secNames.length) {
      html += '<span class="chip chip-accent">security: ' + esc(secNames.join(', ')) + '</span>';
    }
    Object.keys(op).forEach(function (k) {
      if (k.indexOf('x-') !== 0) { return; }
      var val = op[k];
      var text = typeof val === 'object' && val !== null ? JSON.stringify(val) : String(val);
      html += '<span class="chip">' + esc(k) + ': ' + esc(text) + '</span>';
    });
    html += '</div>';
    html += '<div class="url-bar"><span class="url-method">' + esc(item.method.toUpperCase()) + '</span>' +
      '<span class="url-text" id="op-url">' + esc(fullUrl) + '</span>' +
      '<button class="btn btn-sm copy-btn" id="copy-url" type="button">复制 URL</button></div>';

    // parameters grouped by location
    var groups = groupedParameters(item);
    var groupHtml = '';
    PARAM_GROUPS.forEach(function (pair) {
      var loc = pair[0];
      var list = groups[loc];
      if (!list || !list.length) { return; }
      groupHtml += '<div class="sub-title">' + esc(pair[1]) + '</div>';
      groupHtml += '<table><thead><tr><th>名称</th><th>类型</th><th>必填</th><th>说明</th><th style="width:34%">值 / 示例</th></tr></thead><tbody>';
      list.forEach(function (p) {
        var schema = p.schema || {};
        if (p.$ref) {
          var resolved = resolveRef(spec, p.$ref);
          if (resolved) { p = resolved; schema = p.schema || {}; }
        }
        var extra = paramConstraints(schema);
        if (schema.enum) { extra += ' <span class="chip">enum: ' + esc(schema.enum.join(' | ')) + '</span>'; }
        if (p['x-refModel']) { extra += ' <span class="chip chip-accent">refModel: ' + esc(p['x-refModel']) + '</span>'; }
        if (p['x-dictCode']) { extra += ' <span class="chip chip-accent">dict: ' + esc(p['x-dictCode']) + '</span>'; }
        var required = p.required || loc === 'path';
        groupHtml += '<tr><td><span class="param-name">' + esc(p.name) + '</span></td>' +
          '<td><span class="param-type">' + esc(schemaType(spec, schema)) + '</span></td>' +
          '<td>' + (required ? '<span class="required" style="margin-left:0">*</span>' : '否') + '</td>' +
          '<td>' + esc(p.description || '') + extra + '</td>' +
          '<td>' + paramInput({ name: p.name, in: loc, example: p.example }, spec, schema) + '</td></tr>';
      });
      groupHtml += '</tbody></table>';
    });
    if (groupHtml) {
      html += '<div class="section-title">请求参数</div>' + groupHtml;
    }

    // request body
    if (op.requestBody) {
      var rb = op.requestBody;
      if (rb.$ref) {
        var resolvedRb = resolveRef(spec, rb.$ref);
        if (resolvedRb) { rb = resolvedRb; }
      }
      var content = rb.content || {};
      var cts = Object.keys(content);
      var ct = cts[0] || 'application/json';
      var rbSchema = (content[ct] || {}).schema || {};
      html += '<div class="section-title">请求体' + (rb.required ? ' <span class="required">*</span>' : '') + '</div>';
      if (rb.description) { html += '<div class="muted small">' + esc(rb.description) + '</div>'; }
      if (cts.length > 1) {
        html += '<select id="rb-content-type" class="param-input" style="max-width:280px;margin:6px 0">' +
          cts.map(function (c) { return '<option value="' + esc(c) + '">' + esc(c) + '</option>'; }).join('') + '</select>';
      } else {
        html += '<div class="meta-row"><span class="chip">' + esc(ct) + '</span></div>';
      }
      var rbSchemaHtml = '';
      cts.forEach(function (c, idx) {
        var sc = (content[c] || {}).schema || {};
        rbSchemaHtml += '<div class="rb-schema-block' + (idx === 0 ? '' : ' hidden') + '" data-ct="' + esc(c) + '">' +
          renderSchemaTree(spec, sc, 0, {}) + '</div>';
      });
      if (!cts.length) { rbSchemaHtml = renderSchemaTree(spec, rbSchema, 0, {}); }
      html += '<details class="collapsible" open><summary>Schema</summary><div class="collapsible-body" id="rb-schema-wrap">' + rbSchemaHtml + '</div></details>';
      function bodyEditorFor(c) {
        var ctype = c || 'application/json';
        var sc = (content[ctype] || {}).schema || {};
        if (ctype.indexOf('multipart/form-data') >= 0 || ctype.indexOf('application/x-www-form-urlencoded') >= 0) {
          return formBodyEditorHtml(spec, ctype, sc);
        }
        var sample = sampleFromSchema(spec, sc, 0, {});
        var sampleText = sample === null || sample === undefined ? '' : safeJson(sample);
        return '<textarea id="rb-body" class="param-input" placeholder="请求体">' + esc(sampleText) + '</textarea>';
      }
      html += '<div id="rb-editor">' + bodyEditorFor(ct) + '</div>';
    }

    html += '<div class="section-title">响应</div>' + renderResponses(op);

    // try it out
    html += '<div class="try-bar">' +
      '<button id="btn-try" class="btn btn-primary" type="button">Try it out</button>' +
      '<button id="btn-curl" class="btn" type="button">生成 cURL</button>' +
      '<button id="btn-clear" class="btn" type="button">清空</button></div>';
    html += '<div id="try-params" class="try-panel' + (state.tryOpen ? '' : ' hidden') + '">';
    html += '<div class="try-grid"><div><label class="try-field-label">Server</label>' +
      '<input id="try-server" class="param-input" value="' + esc(server) + '"/></div>' +
      '<div><label class="try-field-label">附加 Header（每行 key: value）</label>' +
      '<textarea id="try-headers" class="param-input" style="min-height:54px" placeholder="X-Trace-Id: demo"></textarea></div></div>';
    html += '<div class="try-bar"><button id="btn-execute" class="btn btn-primary" type="button">发送请求</button>' +
      '<button id="btn-copy-curl" class="btn" type="button">复制 cURL</button></div>';
    html += '</div>';
    html += '<div id="try-result" class="try-panel hidden"></div>';
    html += '</div>';

    $('detail').innerHTML = html;

    $('crumb-home').addEventListener('click', function () { showOverview(true); });
    $('copy-url').addEventListener('click', function () { copyText(fullUrl); });
    var ctSel = $('rb-content-type');
    if (ctSel) {
      ctSel.addEventListener('change', function () {
        var editor = $('rb-editor');
        if (editor) { editor.innerHTML = bodyEditorFor(ctSel.value); }
        document.querySelectorAll('.rb-schema-block').forEach(function (blk) {
          blk.classList.toggle('hidden', blk.getAttribute('data-ct') !== ctSel.value);
        });
      });
    }
    $('btn-try').addEventListener('click', function () {
      state.tryOpen = !state.tryOpen;
      $('try-params').classList.toggle('hidden', !state.tryOpen);
      $('btn-try').textContent = state.tryOpen ? 'Close' : 'Try it out';
    });
    $('btn-execute').addEventListener('click', function () {
      state.tryOpen = true;
      $('try-params').classList.remove('hidden');
      $('btn-try').textContent = 'Close';
      runTry(item);
    });
    $('btn-curl').addEventListener('click', function () { showCurl(item); });
    $('btn-copy-curl').addEventListener('click', function () {
      copyText(curlCommand(buildRequest(item)));
    });
    $('btn-clear').addEventListener('click', function () {
      $('try-result').classList.add('hidden');
      $('try-result').innerHTML = '';
      var rbBody = $('rb-body');
      if (rbBody) { rbBody.value = ''; }
      document.querySelectorAll('.rb-field').forEach(function (el) { el.value = ''; });
      document.querySelectorAll('.rb-field-file').forEach(function (el) { el.value = ''; });
      document.querySelectorAll('.param-value').forEach(function (el) { el.value = ''; });
      var eh = $('try-headers');
      if (eh) { eh.value = ''; }
      showToast('已清空');
    });
    if (state.tryOpen) { $('btn-try').textContent = 'Close'; }
  }

  function collectInputs(item) {
    var values = { path: {}, query: {}, header: {}, cookie: {} };
    var arrays = {};
    var objects = {};
    document.querySelectorAll('.param-value').forEach(function (el) {
      var v = el.value;
      if (v !== '') {
        var loc = el.getAttribute('data-in');
        var name = el.getAttribute('data-name');
        if (!values[loc]) { values[loc] = {}; }
        values[loc][name] = v;
        if (el.getAttribute('data-array') === '1') { arrays[loc + ':' + name] = true; }
        if (el.getAttribute('data-object') === '1') { objects[loc + ':' + name] = true; }
      }
    });
    var ctSel = $('rb-content-type');
    var ct = ctSel ? ctSel.value : (item.op.requestBody && item.op.requestBody.content ? Object.keys(item.op.requestBody.content)[0] : 'application/json');
    if (!ct) { ct = 'application/json'; }
    var body = '';
    var mode = 'raw';
    var fields = [];
    var formEl = document.querySelector('#rb-editor .rb-form');
    if (formEl) {
      mode = ct.indexOf('multipart/form-data') >= 0 ? 'multipart' : 'urlencoded';
      formEl.querySelectorAll('.rb-field').forEach(function (el) {
        fields.push({ name: el.getAttribute('data-field'), value: el.value, file: null });
      });
      formEl.querySelectorAll('.rb-field-file').forEach(function (el) {
        var f = el.files && el.files[0];
        if (f) { fields.push({ name: el.getAttribute('data-field'), value: '', file: f, fileName: f.name }); }
      });
    } else {
      var rb = $('rb-body');
      body = rb ? rb.value : '';
    }
    var extraHeaders = [];
    var eh = $('try-headers');
    if (eh && eh.value) {
      eh.value.split(/\r?\n/).forEach(function (line) {
        var idx = line.indexOf(':');
        if (idx > 0) { extraHeaders.push([line.slice(0, idx).trim(), line.slice(idx + 1).trim()]); }
      });
    }
    return { values: values, arrays: arrays, objects: objects, body: body, mode: mode, fields: fields,
      contentType: ct, extraHeaders: extraHeaders };
  }

  function buildRequest(item) {
    var server = ($('try-server') && $('try-server').value) || defaultServer();
    server = server.replace(/\/$/, '');
    var path = item.path;
    var inputs = collectInputs(item);
    Object.keys(inputs.values.path || {}).forEach(function (k) {
      path = path.replace(new RegExp('\\{' + k.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '\\}', 'g'), encodeURIComponent(inputs.values.path[k]));
    });
    var urlStr = /^https?:\/\//i.test(server) ? server + path : server + path;
    var urlObj = new URL(urlStr, location.origin);
    Object.keys(inputs.values.query || {}).forEach(function (k) {
      var v = inputs.values.query[k];
      if (inputs.arrays['query:' + k]) {
        v.split(',').forEach(function (part) { urlObj.searchParams.append(k, part.trim()); });
      } else if (inputs.objects['query:' + k]) {
        try {
          var o = JSON.parse(v);
          Object.keys(o).forEach(function (ok) { urlObj.searchParams.append(k + '[' + ok + ']', String(o[ok])); });
        } catch (e) { urlObj.searchParams.set(k, v); }
      } else {
        urlObj.searchParams.set(k, v);
      }
    });
    var headers = {};
    Object.keys(inputs.values.header || {}).forEach(function (k) { headers[k] = inputs.values.header[k]; });
    inputs.extraHeaders.forEach(function (kv) { headers[kv[0]] = kv[1]; });
    var cookiePairs = Object.keys(inputs.values.cookie || {}).map(function (k) {
      return k + '=' + inputs.values.cookie[k];
    });
    if (cookiePairs.length && !headers['Cookie'] && !headers['cookie']) {
      headers['Cookie'] = cookiePairs.join('; ');
    }
    parseGlobalParams().forEach(function (gp) {
      if (gp.location === 'query') { urlObj.searchParams.set(gp.name, gp.value); }
      else if (gp.location === 'cookie') {
        var cp = headers['Cookie'] || headers['cookie'] || '';
        headers['Cookie'] = (cp ? cp + '; ' : '') + gp.name + '=' + gp.value;
      } else { headers[gp.name] = gp.value; }
    });
    var method = item.method.toUpperCase();
    var body = null;
    var fields = [];
    if (!['GET', 'HEAD'].includes(method)) {
      if (inputs.mode === 'multipart') {
        var fd = new FormData();
        inputs.fields.forEach(function (f) {
          if (f.file) { fd.append(f.name, f.file, f.fileName || f.file.name); }
          else if (f.value !== '') { fd.append(f.name, f.value); }
        });
        fields = inputs.fields;
        body = fd;
      } else if (inputs.mode === 'urlencoded') {
        var usp = new URLSearchParams();
        inputs.fields.forEach(function (f) {
          if (f.value !== '') { usp.append(f.name, f.value); }
        });
        fields = inputs.fields;
        body = usp;
      } else if (inputs.body !== '') {
        body = inputs.body;
        headers['Content-Type'] = headers['Content-Type'] || inputs.contentType;
      }
    }
    applyAuthToRequest(headers, urlObj, item.op.security);
    return { url: urlObj.toString(), method: method, headers: headers, body: body,
      mode: inputs.mode, fields: fields, contentType: inputs.contentType };
  }

  function curlCommand(req) {
    var parts = ['curl -X ' + req.method + " '" + req.url + "'"];
    Object.keys(req.headers).forEach(function (k) {
      parts.push("-H '" + k + ': ' + String(req.headers[k]).replace(/'/g, "'\\''") + "'");
    });
    if (req.mode === 'multipart') {
      req.fields.forEach(function (f) {
        if (f.file) { parts.push("-F '" + f.name + '=@' + (f.fileName || 'file') + "'"); }
        else if (f.value !== '') { parts.push("-F '" + f.name + '=' + String(f.value).replace(/'/g, "'\\''") + "'"); }
      });
    } else if (req.mode === 'urlencoded') {
      req.fields.forEach(function (f) {
        if (f.value !== '') { parts.push("--data-urlencode '" + f.name + '=' + String(f.value).replace(/'/g, "'\\''") + "'"); }
      });
    } else if (req.body) {
      parts.push("--data-raw '" + req.body.replace(/'/g, "'\\''") + "'");
    }
    return parts.join(' \\\n  ');
  }

  function showResultBox(html) {
    var box = $('try-result');
    box.innerHTML = html;
    box.classList.remove('hidden');
    box.querySelectorAll('.resp-tab').forEach(function (tab) {
      tab.addEventListener('click', function () {
        var target = tab.getAttribute('data-target');
        box.querySelectorAll('.resp-tab').forEach(function (t) { t.classList.toggle('active', t === tab); });
        box.querySelectorAll('.resp-pane').forEach(function (p) { p.classList.toggle('hidden', p.id !== target); });
      });
    });
  }

  function showCurl(item) {
    var req = buildRequest(item);
    var curl = curlCommand(req);
    var html = '<div class="resp-box"><div class="resp-head"><b>cURL</b>' +
      '<button class="btn btn-sm" id="copy-curl-inline" type="button">复制</button></div>' +
      '<pre class="code">' + esc(curl) + '</pre></div>';
    showResultBox(html);
    var btn = $('copy-curl-inline');
    if (btn) { btn.addEventListener('click', function () { copyText(curl); }); }
  }

  async function runTry(item) {
    var req = buildRequest(item);
    showResultBox('<div class="resp-box"><div class="resp-head"><b>发送中…</b><span class="chip">' + esc(req.method) + ' ' + esc(req.url) + '</span></div></div>');
    var started = performance.now();
    try {
      var fetchOpts = { method: req.method, headers: req.headers };
      if (req.body !== null && req.body !== undefined && req.body !== '') { fetchOpts.body = req.body; }
      var res = await fetch(req.url, fetchOpts);
      var ms = Math.round(performance.now() - started);
      var text = await res.text();
      pushDebugHistory({ method: req.method, url: req.url, status: res.status, ms: ms, at: new Date().toISOString(), op: item.key || '' });
      var respHeaders = [];
      res.headers.forEach(function (v, k) { respHeaders.push(k + ': ' + v); });
      var curl = curlCommand(req);
      var html = '<div class="resp-box"><div class="resp-head">' +
        '<span class="badge ' + (res.ok ? 'post' : 'delete') + '">' + res.status + ' ' + esc(res.statusText) + '</span>' +
        '<span class="chip">耗时 ' + ms + ' ms</span>' +
        '<span class="chip">' + esc(req.method) + ' ' + esc(req.url) + '</span></div>';
      html += '<div class="resp-tabs">' +
        '<button class="resp-tab active" data-target="resp-pane-body" type="button">Response Body</button>' +
        '<button class="resp-tab" data-target="resp-pane-headers" type="button">Response Headers</button>' +
        '<button class="resp-tab" data-target="resp-pane-curl" type="button">Request cURL</button></div>';
      html += '<div id="resp-pane-body" class="resp-pane"><div class="try-bar">' +
        '<button class="btn btn-sm" id="resp-copy-btn" type="button">复制响应</button>' +
        '<button class="btn btn-sm" id="resp-download-btn" type="button">下载响应</button>' +
        '<button class="btn btn-sm" id="resp-raw-btn" type="button">Raw</button></div>' +
        '<pre class="code" id="resp-body-pre">' + highlightJson(text) + '</pre></div>';
      html += '<div id="resp-pane-headers" class="resp-pane hidden"><pre class="code">' + esc(respHeaders.join('\n')) + '</pre></div>';
      html += '<div id="resp-pane-curl" class="resp-pane hidden"><pre class="code">' + esc(curl) + '</pre></div>';
      html += '</div>';
      showResultBox(html);
      var rawShown = false;
      var pre = $('resp-body-pre');
      var cp = $('resp-copy-btn');
      if (cp) { cp.addEventListener('click', function () { copyText(text); }); }
      var dl = $('resp-download-btn');
      if (dl) { dl.addEventListener('click', function () {
        var ct = res.headers.get('content-type') || 'application/octet-stream';
        var ext = ct.indexOf('json') >= 0 ? '.json' : (ct.indexOf('html') >= 0 ? '.html' : (ct.indexOf('xml') >= 0 ? '.xml' : '.txt'));
        var blob = new Blob([text], { type: ct });
        var a = document.createElement('a');
        a.href = URL.createObjectURL(blob);
        a.download = 'response-' + Date.now() + ext;
        document.body.appendChild(a); a.click();
        setTimeout(function () { URL.revokeObjectURL(a.href); a.remove(); }, 500);
      }); }
      var rawBtn = $('resp-raw-btn');
      if (rawBtn && pre) { rawBtn.addEventListener('click', function () {
        rawShown = !rawShown;
        pre.innerHTML = rawShown ? esc(text) : highlightJson(text);
        rawBtn.textContent = rawShown ? 'Pretty' : 'Raw';
      }); }
    } catch (e) {
      pushDebugHistory({ method: req.method, url: req.url, status: 0, ms: Math.round(performance.now() - started), at: new Date().toISOString(), op: item.key || '', error: String(e.message || e) });
      var failCurl = curlCommand(req);
      showResultBox('<div class="resp-box"><div class="resp-head"><span class="badge delete">ERROR</span>' +
        '<span>' + esc(e.message || String(e)) + '</span></div>' +
        '<pre class="code">' + esc('请求失败：可能是跨域(CORS)或网络不可达。\n' + failCurl) + '</pre></div>');
    }
  }

  /* ---------- cross-repo asset inventory ---------- */

  function assetBase() {
    return new URL('../assets/', location.href).toString();
  }

  function camelizeKey(k) {
    return k.replace(/_([a-z0-9])/g, function (_, c) { return c.toUpperCase(); });
  }

  function camelizeDeep(v) {
    if (Array.isArray(v)) { return v.map(camelizeDeep); }
    if (v && typeof v === 'object') {
      var out = {};
      Object.keys(v).forEach(function (k) {
        if (k === '__proto__' || k === 'constructor' || k === 'prototype') { return; }
        out[camelizeKey(k)] = camelizeDeep(v[k]);
      });
      return out;
    }
    return v;
  }

  async function fetchAsset(path, options) {
    var opts = options || {};
    var headers = opts.headers || {};
    headers['Accept'] = 'application/json';
    opts.headers = headers;
    var res = await fetch(assetBase() + path, opts);
    var text = await res.text();
    var json = null;
    try { json = text ? JSON.parse(text) : null; } catch (e) { throw new Error('资产接口返回非 JSON（HTTP ' + res.status + '）'); }
    if (!res.ok) {
      var msg = json && (json.message || json.msg || json.error) ? (json.message || json.msg || json.error) : ('HTTP ' + res.status);
      if (res.status === 401) { msg = '未登录或登录已过期（HTTP 401），请先登录后重试'; }
      throw new Error(msg);
    }
    var data = json;
    if (json && typeof json === 'object' && Object.prototype.hasOwnProperty.call(json, 'success')) {
      if (!json.success) { throw new Error(json.message || json.msg || '资产接口返回失败'); }
      data = json.data;
    }
    if (typeof path === 'string' && path.indexOf('export') === 0) { return data; }
    return camelizeDeep(data);
  }

  function assetFilterQuery(base, extra) {
    var qs = new URLSearchParams();
    var f = state.assetFilter || {};
    if (base === 'ep') {
      if (f.repo) qs.set('repo', f.repo);
      if (f.method) qs.set('method', f.method);
      if (f.tag) qs.set('tag', f.tag);
      if (f.keyword) qs.set('keyword', f.keyword);
    } else {
      if (f.repo) qs.set('repo', f.repo);
      if (state.assetModelKeyword) qs.set('keyword', state.assetModelKeyword);
    }
    Object.keys(extra || {}).forEach(function (k) { qs.set(k, extra[k]); });
    return qs.toString();
  }
  var endpointLoadSeq = 0;
  async function reloadEndpointPage() {
    if (!state.asset) { return; }
    var seq = ++endpointLoadSeq;
    try {
      var p = await fetchAsset('endpoints/page?' + assetFilterQuery('ep', { offset: 0, limit: 300 }));
      if (seq !== endpointLoadSeq) { return; }
      state.asset.endpoints = p.items || [];
      state.asset.epTotal = p.total || 0;
      state.assetEpLimit = 300;
      renderAssetEndpointRows();
    } catch (e) { showToast('接口分页加载失败：' + (e.message || e)); }
  }
  var modelLoadSeq = 0;
  async function reloadModelPage() {
    if (!state.asset) { return; }
    var seq = ++modelLoadSeq;
    try {
      var p = await fetchAsset('models/page?' + assetFilterQuery('model', { offset: 0, limit: 300 }));
      if (seq !== modelLoadSeq) { return; }
      state.asset.models = p.items || [];
      state.asset.modelTotal = p.total || 0;
      state.assetModelLimit = 300;
      renderAssetModels();
    } catch (e) { showToast('模型分页加载失败：' + (e.message || e)); }
  }
  async function loadMoreEndpoints() {
    if (!state.asset) { return; }
    try {
      var p = await fetchAsset('endpoints/page?' + assetFilterQuery('ep', { offset: (state.asset.endpoints || []).length, limit: 300 }));
      state.asset.endpoints = (state.asset.endpoints || []).concat(p.items || []);
      state.asset.epTotal = p.total || state.asset.epTotal;
      state.assetEpLimit = state.asset.endpoints.length;
      renderAssetEndpointRows();
    } catch (e) { showToast('加载更多失败：' + (e.message || e)); }
  }
  async function loadMoreModels() {
    if (!state.asset) { return; }
    try {
      var p = await fetchAsset('models/page?' + assetFilterQuery('model', { offset: (state.asset.models || []).length, limit: 300 }));
      state.asset.models = (state.asset.models || []).concat(p.items || []);
      state.asset.modelTotal = p.total || state.asset.modelTotal;
      state.assetModelLimit = state.asset.models.length;
      renderAssetModels();
    } catch (e) { showToast('加载更多失败：' + (e.message || e)); }
  }

  async function loadAssets(force) {
    state.assetLoading = true;
    state.assetError = '';
    state.assetEpLimit = 300;
    state.assetModelLimit = 300;
    state.assetHistory = null;
    state.assetHistoryError = '';
    state.assetDiff = null;
    state.assetSecurity = null;
    state.assetSecurityError = '';
    renderAssets();
    try {
      if (force) { await fetchAsset('refresh', { method: 'POST' }); }
      var results = await Promise.all([
        fetchAsset('overview'),
        fetchAsset('endpoints/page?offset=0&limit=300'),
        fetchAsset('models/page?offset=0&limit=300')
      ]);
      var epPage = results[1] || {};
      var modelPage = results[2] || {};
      state.asset = { overview: results[0] || {}, endpoints: epPage.items || [], epTotal: epPage.total || 0,
        models: modelPage.items || [], modelTotal: modelPage.total || 0 };
    } catch (e) {
      state.assetError = e.message || String(e);
    } finally {
      state.assetLoading = false;
      if (state.view === 'assets') { renderAssets(); }
    }
  }

  function renderAssets() {
    if (state.view !== 'assets') { return; }
    $('models-panel').classList.add('hidden');
    var detail = $('detail');
    detail.classList.remove('hidden');
    if (state.assetLoading && !state.asset) {
      detail.innerHTML = '<div class="empty">正在感知各仓 API 资产…</div>';
      return;
    }
    if (state.assetError && !state.asset) {
      detail.innerHTML = '<div class="overview-card"><h1 class="overview-title">跨仓 API 资产归纳</h1>'
        + '<div class="empty" style="margin-top:16px"><b>资产接口不可用：</b>' + esc(state.assetError)
        + '<br/><span class="small">资产归纳由 z-meta-web 的 /api/meta/assets/** 提供；纯 starter 宿主未装配该接口。</span>'
        + '<div style="margin-top:12px"><button id="asset-retry" class="btn btn-primary">重试</button></div></div></div>';
      var retryBtn = $('asset-retry');
      if (retryBtn) { retryBtn.addEventListener('click', function () { state.asset = null; loadAssets(false); }); }
      return;
    }
    var a = state.asset || { overview: {}, endpoints: [], models: [] };
    var ov = a.overview || {};
    var s = ov.summary || {};
    var srcLabels = { self: '本进程', config: '显式配置', naming: 'Z-Config命名' };
    var html = '<div class="overview-card">';
    html += '<div class="overview-head"><div><h1 class="overview-title">跨仓 API 资产归纳</h1>';
    html += '<div class="muted small" style="margin-top:6px">快照 ' + esc(ov.generatedAt || '') + ' · 由 z-meta 主动感知各仓 OpenAPI 文档</div></div>';
    html += '<div class="asset-toolbar"><button id="asset-refresh-btn" class="btn btn-primary btn-sm">' + (state.assetLoading ? '刷新中…' : '刷新资产') + '</button>'
      + '<button id="asset-export-btn" class="btn btn-sm">导出 JSON</button>'
      + '<button id="asset-history-btn" class="btn btn-sm">' + (state.assetHistoryOpen ? '收起历史' : '历史/对比') + '</button>'
      + '<button id="asset-security-btn" class="btn btn-sm">' + (state.assetSecurityOpen ? '收起安全检查' : '安全检查') + '</button></div></div>';
    html += '<div id="asset-history-box"></div>';
    html += '<div id="asset-security-box"></div>';
    html += '<div class="overview-stats">';
    html += statCard(s.repoCount || 0, '已感知仓库');
    html += statCard(s.okRepoCount || 0, '成功');
    html += statCard(s.failedRepoCount || 0, '失败');
    html += statCard(s.endpointCount || 0, '接口总数');
    html += statCard(s.uniquePathCount || 0, '去重路径');
    html += statCard(s.modelCount || 0, '数据模型');
    html += statCard(s.uniqueModelCount || 0, '去重模型');
    html += statCard(s.tagCount || 0, '接口分组');
    html += statCard(s.causeCount || 0, '因果边');
    html += '</div>';
    var methods = ov.methods || {};
    html += '<div class="overview-section"><div class="section-title">方法分布</div><div class="meta-row">';
    Object.keys(methods).forEach(function (m) {
      if (!methods[m]) { return; }
      html += '<span class="chip"><span class="badge ' + esc(m.toLowerCase()) + '" style="display:inline-flex;margin-right:4px">' + esc(m) + '</span>' + methods[m] + '</span>';
    });
    if (!Object.keys(methods).some(function (m) { return methods[m]; })) { html += '<span class="muted">暂无接口</span>'; }
    html += '</div></div>';
    var disc = ov.discovery || {};
    html += '<div class="overview-section"><div class="section-title">感知来源</div><div class="kv-list">';
    html += '<div class="kv-key">显式配置</div><div>' + esc(disc.configuredRepoCount || 0) + ' 个仓库地址</div>';
    html += '<div class="kv-key">本进程</div><div>' + (disc.includeSelf ? '已纳入' : '未纳入') + '</div>';
    html += '<div class="kv-key">Z-Config 命名</div><div>' + (disc.namingEnabled ? ('已启用 · ' + esc(disc.namingServerAddr || '')) : '未启用') + '</div>';
    html += '</div>';
    if (disc.namingFailed && disc.namingError) { html += '<div class="asset-warning">命名中心拉取失败：' + esc(disc.namingError) + '</div>'; }
    html += '<div class="asset-steps" style="margin-top:8px">发现顺序：本进程自产文档 → z.meta.assets.repos 显式地址 → Z-Config 命名中心健康实例；每仓首选 /api/meta/openapi.json，404 回退 /v3/api-docs、/v2/api-docs。</div>';
    html += '</div>';
    var tags = ov.tags || [];
    html += '<div class="overview-section"><div class="section-title">标签分布（' + tags.length + '）</div><div class="tag-cards">';
    tags.slice(0, 60).forEach(function (t) {
      html += '<button class="tag-card asset-tag-card" data-tag="' + esc(t.name) + '" title="' + esc((t.repos || []).join('、')) + '"><span>' + esc(t.name) + '</span><span class="count">' + t.count + ' / ' + (t.repoCount || 0) + '仓</span></button>';
    });
    if (!tags.length) { html += '<span class="muted">暂无标签</span>'; }
    html += '</div></div>';
    var repos = ov.repos || [];
    html += '<div class="overview-section"><div class="section-title">仓库明细（' + repos.length + '）</div><div class="asset-table-wrap"><table><thead><tr><th>仓库</th><th>来源</th><th>状态</th><th>文档</th><th>接口</th><th>模型</th><th>分组</th><th>因果</th><th>耗时</th><th>说明</th></tr></thead><tbody>';
    repos.forEach(function (r) {
      var status = r.status === 'ok' ? '<span class="status-chip ok">成功</span>' : '<span class="status-chip error">失败</span>';
      var doc = '';
      if (r.title) { doc += '<div>' + esc(r.title) + (r.version ? ' <span class="asset-muted">v' + esc(r.version) + '</span>' : '') + '</div>'; }
      if (r.gitCommit) { doc += '<div class="asset-muted">git ' + esc(String(r.gitCommit).slice(0, 8)) + (r.gitBranch ? ' · ' + esc(r.gitBranch) : '') + '</div>'; }
      var baseUrl = r.baseUrl || '';
      var urlCell = baseUrl.indexOf('http') === 0
        ? '<a class="asset-link" href="' + esc(baseUrl + '/api/meta/openapi-ui/') + '" target="_blank" rel="noopener">' + esc(baseUrl) + '</a>'
        : esc(baseUrl);
      var note = r.status === 'ok' ? (r.artifactId ? '<span class="asset-muted">' + esc(r.artifactId) + '</span>' : '')
        : '<span class="asset-error">' + esc(r.error || '') + '</span>';
      html += '<tr><td><b>' + esc(r.name) + '</b><div class="asset-muted">' + urlCell + '</div></td>';
      html += '<td>' + esc(srcLabels[r.source] || r.source || '') + '</td>';
      html += '<td>' + status + '</td><td>' + (doc || '<span class="asset-muted">-</span>') + '</td>';
      html += '<td>' + (r.endpointCount || 0) + '</td><td>' + (r.modelCount || 0) + '</td><td>' + (r.tagCount || 0) + '</td><td>' + (r.causeCount || 0) + '</td>';
      html += '<td>' + (r.latencyMs != null ? r.latencyMs + 'ms' : '-') + '</td><td>' + note + '</td></tr>';
    });
    if (!repos.length) { html += '<tr><td colspan="10" class="muted">暂无仓库；可在 z.meta.assets.repos 配置或启用 Z-Config 命名中心。</td></tr>'; }
    html += '</tbody></table></div></div></div>';
    html += '<div class="panel"><div class="panel-head"><div class="section-title">接口清单 <span id="asset-ep-count" class="asset-muted"></span></div></div>';
    html += '<div class="asset-controls">';
    html += '<select id="asset-ep-repo" class="param-input"><option value="">全部仓库</option>' + repos.map(function (r) { return '<option value="' + esc(r.name) + '">' + esc(r.name) + '</option>'; }).join('') + '</select>';
    html += '<select id="asset-ep-method" class="param-input"><option value="">全部方法</option>' + ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS', 'TRACE'].map(function (m) { return '<option value="' + m + '">' + m + '</option>'; }).join('') + '</select>';
    html += '<select id="asset-ep-tag" class="param-input"><option value="">全部标签</option>' + tags.map(function (t) { return '<option value="' + esc(t.name) + '">' + esc(t.name) + ' (' + t.count + ')</option>'; }).join('') + '</select>';
    html += '<input id="asset-ep-kw" class="param-input grow" placeholder="搜索路径 / 摘要 / 标签 / 操作类型"/>';
    html += '</div><div id="asset-ep-list" class="asset-table-wrap"></div></div>';
    html += '<div class="panel"><div class="panel-head"><div class="section-title">数据模型 <span id="asset-model-count" class="asset-muted"></span></div>'
      + '<input id="asset-model-kw" class="param-input" style="max-width:240px" placeholder="搜索模型 / 模块 / 仓库"/></div>';
    html += '<div id="asset-model-list"></div></div>';
    detail.innerHTML = html;

    var refreshBtn = $('asset-refresh-btn');
    if (refreshBtn) { refreshBtn.addEventListener('click', function () { loadAssets(true); }); }
    var exportBtn = $('asset-export-btn');
    if (exportBtn) { exportBtn.addEventListener('click', exportAssets); }
    var historyBtn = $('asset-history-btn');
    if (historyBtn) { historyBtn.addEventListener('click', toggleAssetHistory); }
    var securityBtn = $('asset-security-btn');
    if (securityBtn) { securityBtn.addEventListener('click', toggleAssetSecurity); }
    detail.querySelectorAll('.asset-tag-card').forEach(function (card) {
      card.addEventListener('click', function () {
        state.assetFilter.tag = card.getAttribute('data-tag') || '';
        state.assetEpLimit = 300;
        var sel = $('asset-ep-tag');
        if (sel) { sel.value = state.assetFilter.tag; }
        reloadEndpointPage();
      });
    });
    var repoSel = $('asset-ep-repo');
    if (repoSel) {
      repoSel.value = state.assetFilter.repo;
      repoSel.addEventListener('change', function (e) { state.assetFilter.repo = e.target.value; state.assetEpLimit = 300; reloadEndpointPage(); });
    }
    var methodSel = $('asset-ep-method');
    if (methodSel) {
      methodSel.value = state.assetFilter.method;
      methodSel.addEventListener('change', function (e) { state.assetFilter.method = e.target.value; state.assetEpLimit = 300; reloadEndpointPage(); });
    }
    var tagSel = $('asset-ep-tag');
    if (tagSel) {
      tagSel.value = state.assetFilter.tag;
      tagSel.addEventListener('change', function (e) { state.assetFilter.tag = e.target.value; state.assetEpLimit = 300; reloadEndpointPage(); });
    }
    var kwInput = $('asset-ep-kw');
    if (kwInput) {
      kwInput.value = state.assetFilter.keyword;
      var kwTimer = null;
      kwInput.addEventListener('input', function (e) { state.assetFilter.keyword = e.target.value || ''; state.assetEpLimit = 300; clearTimeout(kwTimer); kwTimer = setTimeout(reloadEndpointPage, 200); });
    }
    var modelKw = $('asset-model-kw');
    if (modelKw) {
      modelKw.value = state.assetModelKeyword;
      var mTimer = null;
      modelKw.addEventListener('input', function (e) { state.assetModelKeyword = e.target.value || ''; state.assetModelLimit = 300; clearTimeout(mTimer); mTimer = setTimeout(reloadModelPage, 200); });
    }
    renderAssetHistory();
    renderAssetSecurity();
    renderAssetEndpointRows();
    renderAssetModels();
  }

  async function exportAssets() {
    try {
      var data = await fetchAsset('export');
      var blob = new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' });
      var a = document.createElement('a');
      a.href = URL.createObjectURL(blob);
      a.download = 'api-assets-' + new Date().toISOString().replace(/[:.]/g, '-') + '.json';
      document.body.appendChild(a);
      a.click();
      setTimeout(function () { URL.revokeObjectURL(a.href); a.remove(); }, 500);
      showToast('已导出资产 JSON');
    } catch (e) {
      showToast('导出失败：' + (e.message || String(e)));
    }
  }

  async function toggleAssetHistory() {
    state.assetHistoryOpen = !state.assetHistoryOpen;
    if (state.assetHistoryOpen) {
      state.assetHistoryError = '';
      try { state.assetHistory = await fetchAsset('history'); }
      catch (e) { state.assetHistoryError = e.message || String(e); state.assetHistory = null; }
    }
    var btn = $('asset-history-btn');
    if (btn) { btn.textContent = state.assetHistoryOpen ? '收起历史' : '历史/对比'; }
    renderAssetHistory();
  }

  async function loadAssetDiff(fromId, toId) {
    try {
      var q = [];
      if (fromId) { q.push('from=' + encodeURIComponent(fromId)); }
      if (toId) { q.push('to=' + encodeURIComponent(toId)); }
      state.assetDiff = await fetchAsset('diff' + (q.length ? '?' + q.join('&') : ''));
    } catch (e) {
      state.assetDiff = { message: e.message || String(e) };
    }
    renderAssetHistory();
  }

  async function toggleAssetSecurity() {
    state.assetSecurityOpen = !state.assetSecurityOpen;
    if (state.assetSecurityOpen) {
      state.assetSecurityError = '';
      try { state.assetSecurity = await fetchAsset('security'); }
      catch (e) { state.assetSecurityError = e.message || String(e); state.assetSecurity = null; }
    }
    var btn = $('asset-security-btn');
    if (btn) { btn.textContent = state.assetSecurityOpen ? '收起安全检查' : '安全检查'; }
    renderAssetSecurity();
  }

  function renderAssetSecurity() {
    var box = $('asset-security-box');
    if (!box) { return; }
    if (!state.assetSecurityOpen) { box.innerHTML = ''; return; }
    var html = '<div class="panel" style="margin:12px 0"><div class="panel-head"><div class="section-title">API 安全检查清单</div></div>';
    if (state.assetSecurityError) {
      html += '<div class="asset-warning">安全检查不可用：' + esc(state.assetSecurityError) + '</div></div>';
      box.innerHTML = html;
      return;
    }
    var r = state.assetSecurity;
    if (!r) {
      html += '<div class="muted" style="padding:10px">正在生成安全检查清单…</div></div>';
      box.innerHTML = html;
      return;
    }
    html += '<div style="padding:10px">';
    html += '<div class="muted small" style="margin-bottom:8px">生成时间 ' + esc(r.generatedAt || '') + ' · 范围 ' + esc(r.scope || 'all') + ' · 接口 ' + (r.totalEndpoints || 0)
      + ' · <span class="chip">通过 ' + (r.passCount || 0) + '</span> <span class="chip diff-chg">警告 ' + (r.warnCount || 0) + '</span> <span class="chip diff-del">不通过 ' + (r.failCount || 0) + '</span> <span class="chip">人工 ' + (r.manualCount || 0) + '</span></div>';
    var statusLabel = { pass: '通过', warn: '警告', fail: '不通过', manual: '人工检查' };
    var sevLabel = { high: '高', medium: '中', low: '低' };
    (r.checks || []).forEach(function (c) {
      var cls = c.status === 'fail' ? 'diff-del' : (c.status === 'warn' ? 'diff-chg' : '');
      html += '<div class="overview-section" style="padding:8px 0;border-top:1px solid #eef0f3">';
      html += '<div><span class="chip ' + cls + '">' + esc(statusLabel[c.status] || c.status || '') + '</span> '
        + '<b>' + esc(c.title || c.id) + '</b> <span class="asset-muted">[' + esc(c.category || '') + ' · 严重度 ' + esc(sevLabel[c.severity] || c.severity || '') + (c.count ? ' · 命中 ' + c.count : '') + ']</span></div>';
      if (c.description) { html += '<div class="small" style="margin-top:4px">' + esc(c.description) + '</div>'; }
      if (c.remediation) { html += '<div class="asset-muted small" style="margin-top:2px">建议：' + esc(c.remediation) + '</div>'; }
      if (c.evidence && c.evidence.length) {
        html += '<div class="asset-tag-list" style="margin-top:4px">';
        c.evidence.slice(0, 20).forEach(function (ev) { html += '<span class="chip">' + esc(ev) + '</span>'; });
        if (c.evidence.length > 20) { html += '<span class="asset-muted">…其余 ' + (c.evidence.length - 20) + ' 条</span>'; }
        html += '</div>';
      }
      html += '</div>';
    });
    (r.notes || []).forEach(function (n) { html += '<div class="muted small" style="margin-top:6px">注：' + esc(n) + '</div>'; });
    html += '</div></div>';
    box.innerHTML = html;
  }

  function renderAssetHistory() {
    var box = $('asset-history-box');
    if (!box) { return; }
    if (!state.assetHistoryOpen) { box.innerHTML = ''; return; }
    var html = '<div class="panel" style="margin:12px 0"><div class="panel-head"><div class="section-title">历史快照</div></div>';
    if (state.assetHistoryError) {
      html += '<div class="asset-warning">历史快照不可用：' + esc(state.assetHistoryError) + '</div></div>';
      box.innerHTML = html;
      return;
    }
    var list = state.assetHistory || [];
    if (!list.length) {
      html += '<div class="muted" style="padding:10px">暂无历史快照；随资产刷新自动留痕（z.meta.assets.history-enabled）。</div></div>';
      box.innerHTML = html;
      return;
    }
    html += '<div class="asset-table-wrap"><table><thead><tr><th>快照</th><th>生成时间</th><th>仓库</th><th>接口</th><th>模型</th><th>操作</th></tr></thead><tbody>';
    list.forEach(function (e, idx) {
      var prev = list[idx + 1];
      html += '<tr><td><code>' + esc(e.id) + '</code>' + (idx === 0 ? ' <span class="chip">最新</span>' : '') + '</td>';
      html += '<td>' + esc(e.generatedAt || '') + '</td><td>' + (e.repoCount || 0) + '</td><td>' + (e.endpointCount || 0) + '</td><td>' + (e.modelCount || 0) + '</td>';
      html += '<td>' + (prev ? '<button class="btn btn-sm asset-diff-btn" data-from="' + esc(prev.id) + '" data-to="' + esc(e.id) + '">对比上一份</button>' : '<span class="asset-muted">最早</span>') + '</td></tr>';
    });
    html += '</tbody></table></div>';
    if (list.length >= 2) {
      html += '<div style="padding:8px"><button class="btn btn-sm" id="asset-diff-latest">最新 vs 上一份</button></div>';
    }
    var diff = state.assetDiff;
    if (diff) {
      html += '<div class="overview-section" style="padding:10px"><div class="section-title">差异结果</div>';
      if (diff.message) { html += '<div class="asset-warning">' + esc(diff.message) + '</div>'; }
      if (diff.fromId || diff.toId) {
        html += '<div class="muted small" style="margin-bottom:6px">' + esc(diff.fromId || '') + ' (' + esc(diff.fromGeneratedAt || '') + ') → ' + esc(diff.toId || '') + ' (' + esc(diff.toGeneratedAt || '') + ')</div>';
      }
      function diffList(title, items, cls) {
        if (!items || !items.length) { return ''; }
        var h = '<div style="margin-top:8px"><b>' + title + '（' + items.length + '）</b><div class="asset-tag-list" style="margin-top:4px">';
        items.slice(0, 100).forEach(function (it) { h += '<span class="chip ' + cls + '">' + esc(it) + '</span>'; });
        if (items.length > 100) { h += '<span class="asset-muted">…其余 ' + (items.length - 100) + ' 条</span>'; }
        h += '</div></div>';
        return h;
      }
      function semanticDiff(title, items, cls) {
        if (!items || !items.length) { return ''; }
        var h = '<div style="margin-top:8px"><b>' + title + '（' + items.length + '）</b><div class="asset-tag-list" style="margin-top:4px">';
        items.slice(0, 100).forEach(function (it) {
          var text = (it.method || '') + ' ' + (it.path || '') + ' · ' + (it.detail || it.kind || '');
          if (it.before || it.after) { text += ' [' + (it.before || '∅') + ' → ' + (it.after || '∅') + ']'; }
          h += '<span class="chip ' + cls + '" title="' + esc(it.kind || '') + '">' + esc(it.repo ? it.repo + ' · ' + text : text) + '</span>';
        });
        if (items.length > 100) { h += '<span class="asset-muted">…其余 ' + (items.length - 100) + ' 条</span>'; }
        h += '</div></div>';
        return h;
      }
      html += semanticDiff('破坏性变更', diff.breakingChanges, 'diff-del') + semanticDiff('非破坏性变更', diff.nonBreakingChanges, 'diff-add');
      html += diffList('新增接口', diff.addedEndpoints, 'diff-add') + diffList('删除接口', diff.removedEndpoints, 'diff-del')
        + diffList('变更接口', diff.changedEndpoints, 'diff-chg') + diffList('新增模型', diff.addedModels, 'diff-add')
        + diffList('删除模型', diff.removedModels, 'diff-del') + diffList('变更模型', diff.changedModels, 'diff-chg');
      if (!diff.message && !(diff.addedEndpoints || []).length && !(diff.removedEndpoints || []).length
        && !(diff.changedEndpoints || []).length && !(diff.addedModels || []).length
        && !(diff.removedModels || []).length && !(diff.changedModels || []).length
        && !(diff.breakingChanges || []).length && !(diff.nonBreakingChanges || []).length) {
        html += '<div class="muted">两份快照无差异。</div>';
      }
      html += '</div>';
    }
    html += '</div>';
    box.innerHTML = html;
    box.querySelectorAll('.asset-diff-btn').forEach(function (b) {
      b.addEventListener('click', function () { loadAssetDiff(b.getAttribute('data-from'), b.getAttribute('data-to')); });
    });
    var latestBtn = $('asset-diff-latest');
    if (latestBtn) { latestBtn.addEventListener('click', function () { loadAssetDiff('', ''); }); }
  }

  function renderAssetEndpointRows() {
    var box = $('asset-ep-list');
    if (!box || !state.asset) { return; }
    var list = state.asset.endpoints || [];
    var f = state.assetFilter;
    var kw = (f.keyword || '').trim().toLowerCase();
    var rows = list.filter(function (e) {
      if (f.repo && e.repo !== f.repo) { return false; }
      if (f.method && e.method !== f.method) { return false; }
      if (f.tag && (e.tags || []).indexOf(f.tag) < 0) { return false; }
      if (kw) {
        var hay = [e.repo, e.path, e.summary, e.description, e.operationId, e.operationType, (e.tags || []).join(' ')].join(' ').toLowerCase();
        if (hay.indexOf(kw) < 0) { return false; }
      }
      return true;
    });
    var countEl = $('asset-ep-count');
    var epTotal = state.asset.epTotal != null ? state.asset.epTotal : list.length;
    if (countEl) { countEl.textContent = '(' + rows.length + '/' + epTotal + '，已加载 ' + list.length + ')'; }
    if (!rows.length) {
      box.innerHTML = '<div class="muted" style="padding:12px">没有匹配的接口。</div>';
      return;
    }
    var limit = state.assetEpLimit || 300;
    var html = '<table><thead><tr><th>仓库</th><th>方法</th><th>路径</th><th>摘要</th><th>分组</th><th>操作</th><th>参数</th><th>废弃</th></tr></thead><tbody>';
    rows.slice(0, limit).forEach(function (e) {
      var badges = (e.tags || []).map(function (t) { return '<span class="chip">' + esc(t) + '</span>'; }).join(' ');
      var op = e.operationType ? '<span class="chip chip-accent">' + esc(e.operationType) + '</span>' : '';
      if (e.idempotent === true) { op += ' <span class="chip">幂等</span>'; }
      html += '<tr><td>' + esc(e.repo) + '</td>';
      html += '<td><span class="badge ' + esc(String(e.method || '').toLowerCase()) + '">' + esc(e.method) + '</span></td>';
      html += '<td class="asset-path">' + esc(e.path) + '</td>';
      html += '<td>' + esc(e.summary || '') + (e.description ? '<div class="asset-muted">' + esc(e.description) + '</div>' : '') + '</td>';
      html += '<td><div class="asset-tag-list">' + badges + '</div></td>';
      html += '<td>' + (op || '<span class="asset-muted">-</span>') + '</td>';
      html += '<td>' + (e.parameterCount || 0) + (e.hasRequestBody ? ' +body' : '') + '</td>';
      html += '<td>' + (e.deprecated ? '<span class="status-chip error">废弃</span>' : '') + '</td></tr>';
    });
    html += '</tbody></table>';
    if (list.length < epTotal || rows.length > limit) {
      html += '<div style="padding:8px"><button id="asset-ep-more" class="btn btn-sm">加载更多（服务端共 ' + epTotal + ' 条，已加载 ' + list.length + ' 条）</button></div>';
    }
    box.innerHTML = html;
    var moreBtn = $('asset-ep-more');
    if (moreBtn) {
      moreBtn.addEventListener('click', function () { loadMoreEndpoints(); });
    }
  }

  function renderAssetModels() {
    var box = $('asset-model-list');
    if (!box || !state.asset) { return; }
    var list = state.asset.models || [];
    var kw = (state.assetModelKeyword || '').trim().toLowerCase();
    var rows = list.filter(function (m) {
      if (!kw) { return true; }
      return [m.repo, m.code, m.name, m.module, m.description].join(' ').toLowerCase().indexOf(kw) >= 0;
    });
    var countEl = $('asset-model-count');
    var modelTotal = state.asset.modelTotal != null ? state.asset.modelTotal : list.length;
    if (countEl) { countEl.textContent = '(' + rows.length + '/' + modelTotal + '，已加载 ' + list.length + ')'; }
    if (!rows.length) {
      box.innerHTML = '<div class="muted">没有匹配的模型。</div>';
      return;
    }
    var limit = state.assetModelLimit || 300;
    var html = '';
    rows.slice(0, limit).forEach(function (m) {
      html += '<div class="asset-model-card"><div class="asset-model-head"><span class="model-name">' + esc(m.code) + '</span>';
      if (m.name && m.name !== m.code) { html += '<span>' + esc(m.name) + '</span>'; }
      html += '<span class="chip">' + esc(m.repo) + '</span>';
      if (m.module) { html += '<span class="chip">module: ' + esc(m.module) + '</span>'; }
      html += '<span class="asset-muted">' + (m.fieldCount || 0) + ' 字段</span>';
      if ((m.sharedRepoCount || 0) > 1) {
        html += '<span class="chip asset-shared" title="' + esc((m.sharedRepos || []).join('、')) + '">跨 ' + m.sharedRepoCount + ' 仓共享</span>';
      }
      html += '</div>';
      if (m.description) { html += '<div class="muted small" style="margin-top:4px">' + esc(m.description) + '</div>'; }
      var fields = m.fields || [];
      if (fields.length) {
        html += '<details class="collapsible asset-model-fields"><summary>字段（' + fields.length + '）</summary><div class="collapsible-body"><div class="asset-tag-list">';
        fields.forEach(function (f) {
          var label = (f.name ? f.name + ' · ' : '') + (f.fieldName || '');
          var extra = (f.type ? ' : ' + f.type : '') + (f.refModel ? ' → ' + f.refModel : '') + (f.dictCode ? ' [dict:' + f.dictCode + ']' : '');
          html += '<span class="chip">' + esc(label + extra) + '</span>';
        });
        html += '</div></div></details>';
      }
      html += '</div>';
    });
    if (list.length < modelTotal || rows.length > limit) {
      html += '<div style="padding:8px"><button id="asset-model-more" class="btn btn-sm">加载更多（服务端共 ' + modelTotal + ' 个，已加载 ' + list.length + ' 个）</button></div>';
    }
    box.innerHTML = html;
    var moreBtn = $('asset-model-more');
    if (moreBtn) {
      moreBtn.addEventListener('click', function () { loadMoreModels(); });
    }
  }

  /* ---------- navigation / boot ---------- */

  function closeMobileSidebar() {
    document.body.classList.remove('sidebar-open');
  }

  function updateHomeActive() {
    var home = $('home-btn');
    if (home) { home.classList.toggle('active', state.view === 'overview'); }
    var assetsBtn = $('assets-btn');
    if (assetsBtn) { assetsBtn.classList.toggle('btn-primary', state.view === 'assets'); }
  }

  function setHash(target, push) {
    if (location.hash === target) { return; }
    if (push) { history.pushState(null, '', target); }
    else { history.replaceState(null, '', target); }
  }

  function selectOperation(key, pushHash) {
    var item = findOperation(key);
    if (!item) { return; }
    state.view = 'op';
    state.activeKey = key;
    state.tryOpen = false;
    closeMobileSidebar();
    updateHomeActive();
    renderNav();
    $('models-panel').classList.add('hidden');
    $('detail').classList.remove('hidden');
    renderOperationDetail(item);
    if (pushHash) {
      setHash('#op=' + encodeURIComponent(key), true);
    }
  }

  function showOverview(pushHash) {
    if (!state.spec) { return; }
    state.view = 'overview';
    state.activeKey = '';
    closeMobileSidebar();
    updateHomeActive();
    renderNav();
    renderModels();
    $('models-panel').classList.add('hidden');
    $('detail').classList.remove('hidden');
    renderOverview();
    if (pushHash) { setHash('#overview', true); }
  }

  function showModels(pushHash) {
    if (!state.spec) { return; }
    state.view = 'models';
    closeMobileSidebar();
    updateHomeActive();
    renderNav();
    renderModels();
    if (pushHash) { setHash('#models', true); }
  }

  function showAssets(pushHash, force) {
    state.view = 'assets';
    state.activeKey = '';
    closeMobileSidebar();
    updateHomeActive();
    renderNav();
    $('models-panel').classList.add('hidden');
    $('detail').classList.remove('hidden');
    if (!state.asset || force) {
      loadAssets(!!force);
    } else {
      renderAssets();
    }
    if (pushHash) { setHash('#assets', true); }
  }

  function selectFromHash() {
    var h = location.hash || '';
    if (h === '#assets') { showAssets(false, false); return; }
    if (h.indexOf('#op=') === 0) {
      var key = decodeURIComponent(h.slice(4));
      if (findOperation(key)) { selectOperation(key, false); return; }
    }
    if (h === '#models') { showModels(false); return; }
    showOverview(false);
  }

  async function loadAndRender(url, keepHash) {
    $('detail').classList.remove('hidden');
    $('detail').innerHTML = '<div class="empty">加载文档中…</div>';
    try {
      var raw = await fetchSpec(url);
      state.spec = normalizeSpec(raw);
      state.specUrl = url;
      state.operations = buildOperations(state.spec);
      state.activeKey = '';
      state.view = 'overview';
      state.collapsedTags = {};
      state.modelsFilter = '';
      document.title = (state.spec.info.title || 'API 文档') + ' - API Docs';
      $('doc-title').textContent = state.spec.info.title || 'API 文档';
      $('doc-version').textContent = (state.spec.info.version ? 'v' + state.spec.info.version : '') + ' · ' + state.spec.openapi;
      $('spec-url').value = url;
      renderNav();
      renderModels();
      if (!keepHash) { history.replaceState(null, '', location.pathname + location.search); }
      selectFromHash();
    } catch (e) {
      state.spec = null;
      state.operations = [];
      renderNav();
      $('models-panel').classList.add('hidden');
      $('detail').classList.remove('hidden');
      $('detail').innerHTML = '<div class="empty"><b>文档加载失败：</b>' + esc(e.message || String(e)) + '<br/><span class="small">可输入新的 spec URL 后点击「加载」。</span></div>';
    }
  }

  function bindEvents() {
    $('load-spec').addEventListener('click', function () {
      var u = $('spec-url').value.trim();
      if (u) { loadAndRender(u, false); }
    });
    $('spec-url').addEventListener('keydown', function (e) {
      if (e.key === 'Enter') { $('load-spec').click(); }
    });
    $('filter').addEventListener('input', function (e) {
      state.filter = e.target.value || '';
      renderNav();
    });
    $('method-filter').querySelectorAll('.mf').forEach(function (btn) {
      btn.addEventListener('click', function () {
        var m = btn.getAttribute('data-method');
        state.methodFilter = state.methodFilter === m ? '' : m;
        $('method-filter').querySelectorAll('.mf').forEach(function (b) {
          b.classList.toggle('active', b.getAttribute('data-method') === state.methodFilter);
        });
        renderNav();
      });
    });
    $('home-btn').addEventListener('click', function () { showOverview(true); });
    $('brand-home').addEventListener('click', function (e) {
      e.preventDefault();
      showOverview(true);
    });
    $('toggle-all').addEventListener('click', function () {
      var ops = filteredOps();
      var tags = {};
      ops.forEach(function (o) { o.tags.forEach(function (t) { tags[t] = true; }); });
      var names = Object.keys(tags);
      var filtering = !!(state.filter.trim() || state.methodFilter);
      if (filtering) { return; }
      var allCollapsed = names.length > 0 && names.every(function (t) { return state.collapsedTags[t]; });
      names.forEach(function (t) {
        if (allCollapsed) { delete state.collapsedTags[t]; } else { state.collapsedTags[t] = true; }
      });
      renderNav();
    });
    $('menu-btn').addEventListener('click', function () {
      document.body.classList.toggle('sidebar-open');
    });
    $('sidebar-mask').addEventListener('click', closeMobileSidebar);
    $('auth-btn').addEventListener('click', openModal);
    $('auth-body').addEventListener('click', function (e) {
      var b = e.target.closest ? e.target.closest('[data-oauth-authorize]') : null;
      if (b) { startOAuth(b.getAttribute('data-oauth-authorize')); }
    });
    $('global-btn').addEventListener('click', function () {
      var v = window.prompt('全局参数：每行 "位置:名称:值"，位置为 header/query/cookie（默认 header）\n例如：header:X-Tenant-Id: 1001', state.globalParams);
      if (v === null) { return; }
      state.globalParams = v;
      try { localStorage.setItem('zmeta_openapi_global_params', v); } catch (e) { /* ignore */ }
      showToast('全局参数已保存');
    });
    $('lang-btn').addEventListener('click', function () {
      state.lang = state.lang === 'en' ? 'zh' : 'en';
      try { localStorage.setItem('zmeta_openapi_lang', state.lang); } catch (e) { /* ignore */ }
      applyLang();
      renderNav();
      if (state.view === 'overview') { renderOverview(); }
    });
    $('auth-close').addEventListener('click', closeModal);
    $('auth-save').addEventListener('click', applyAuthFromModal);
    $('auth-clear').addEventListener('click', function () {
      state.auth = {}; saveAuth(); renderAuth();
    });
    $('auth-modal').addEventListener('click', function (e) {
      if (e.target === $('auth-modal')) { closeModal(); }
    });
    $('models-btn').addEventListener('click', function () {
      if (!state.spec) { return; }
      if (state.view === 'models') { showOverview(true); } else { showModels(true); }
    });
    $('assets-btn').addEventListener('click', function () {
      if (state.view === 'assets') { showOverview(true); } else { showAssets(true, false); }
    });
    $('theme-btn').addEventListener('click', function () {
      document.body.classList.toggle('dark');
      try { localStorage.setItem('zmeta_openapi_theme', document.body.classList.contains('dark') ? 'dark' : 'light'); } catch (e) { /* ignore */ }
    });
    window.addEventListener('hashchange', function () { selectFromHash(); });
    window.addEventListener('popstate', function () { selectFromHash(); });
    document.addEventListener('keydown', function (e) {
      if (e.key === 'Escape') {
        if (!$('auth-modal').classList.contains('hidden')) { closeModal(); return; }
        closeMobileSidebar();
        return;
      }
      var tagName = (e.target && e.target.tagName) ? e.target.tagName.toUpperCase() : '';
      var typing = tagName === 'INPUT' || tagName === 'TEXTAREA' || tagName === 'SELECT';
      if ((e.key === '/' && !typing) || ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k')) {
        e.preventDefault();
        $('filter').focus();
        $('filter').select();
      }
    });
  }

  async function boot() {
    try {
      if (localStorage.getItem('zmeta_openapi_theme') === 'dark') { document.body.classList.add('dark'); }
    } catch (e) { /* ignore */ }
    bindEvents();
    var url = defaultSpecUrl();
    if (!new URLSearchParams(location.search).get('url')) {
      try {
        var cfgUrl = new URL('config', location.href).toString();
        var cfgRes = await fetch(cfgUrl);
        if (cfgRes.ok) {
          var cfgJson = await cfgRes.json();
          var cfgData = cfgJson && cfgJson.data ? cfgJson.data : cfgJson;
          if (cfgData && cfgData.specUrl) {
            url = new URL(cfgData.specUrl, location.origin).toString();
          }
          if (cfgData && cfgData.assetsEnabled === false) {
            state.assetsEnabled = false;
            var assetBtn = $('assets-btn');
            if (assetBtn) { assetBtn.classList.add('hidden'); }
          }
        }
      } catch (e) { /* fallback to derived URL */ }
    }
    await loadAndRender(url, true);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
  applyLang();
})();
