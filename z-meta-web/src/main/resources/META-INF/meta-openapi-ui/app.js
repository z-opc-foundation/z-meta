/* z-meta 自研 OpenAPI 文档 UI 引擎 —— 零第三方依赖，能力对齐 Swagger UI。
 * 支持 OpenAPI 3.0 / 3.1 与 Swagger 2.0。 */
(function () {
  'use strict';

  var state = {
    spec: null,
    specUrl: '',
    operations: [],
    activeKey: '',
    filter: '',
    methodFilter: '',
    auth: loadAuth(),
    modelsOpen: false
  };

  function $(id) { return document.getElementById(id); }
  function esc(v) {
    return String(v == null ? '' : v)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
  }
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

  /* ---------- spec loading / normalization ---------- */

  function defaultSpecUrl() {
    var qs = new URLSearchParams(location.search);
    if (qs.get('url')) { return qs.get('url'); }
    // /api/meta/openapi-ui -> ../openapi.json
    return new URL('../openapi.json', location.href).toString();
  }

  async function fetchSpec(url) {
    var res = await fetch(url, { headers: { 'Accept': 'application/json, application/yaml, text/yaml, */*' } });
    if (!res.ok) { throw new Error('加载失败 HTTP ' + res.status); }
    var text = await res.text();
    try {
      return JSON.parse(text);
    } catch (e) {
      throw new Error('文档不是合法 JSON（当前自研 UI 支持 JSON 格式的 OpenAPI/Swagger 描述）');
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
      tags: s.tags || []
    };
    if (s.host || s.basePath) {
      var scheme = (s.schemes && s.schemes[0]) || 'http';
      out.servers.push({ url: scheme + '://' + (s.host || location.host) + (s.basePath || '') });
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
            op.requestBody = op.requestBody || { content: { 'application/x-www-form-urlencoded': { schema: { type: 'object', properties: {} } } } };
            var rf = op.requestBody.content['application/x-www-form-urlencoded'].schema;
            rf.properties[pr.name] = pr;
            if (pr.required) { rf.required = (rf.required || []).concat(pr.name); }
          } else {
            newParams.push(pr);
          }
        });
        op.parameters = newParams;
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

  function sampleFromSchema(spec, schema, depth) {
    depth = depth || 0;
    if (!schema || depth > 6) { return null; }
    if (schema.$ref) {
      var target = resolveRef(spec, schema.$ref);
      // 防止递归 $ref 无限展开
      if (depth > 0 && target && target.properties && hasSelfRef(target)) { return {}; }
      return sampleFromSchema(spec, target, depth + 1);
    }
    if (schema.example !== undefined) { return schema.example; }
    if (schema.examples && schema.examples.length) { return schema.examples[0]; }
    if (schema.default !== undefined) { return schema.default; }
    if (schema.enum && schema.enum.length) { return schema.enum[0]; }
    if (schema.type === 'array') {
      return [sampleFromSchema(spec, schema.items || {}, depth + 1)];
    }
    if (schema.properties) {
      var obj = {};
      Object.keys(schema.properties).forEach(function (k) {
        obj[k] = sampleFromSchema(spec, schema.properties[k], depth + 1);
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

  function hasSelfRef(schema) {
    try {
      var s = JSON.stringify(schema);
      return s.indexOf('$ref') >= 0;
    } catch (e) { return false; }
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
      seen = Object.assign({}, seen); seen[refName] = true;
      return label + renderSchemaTree(spec, resolved, depth, seen);
    }
    var html = '';
    var base = '<span class="schema-type">' + esc(schemaType(spec, schema)) + '</span>';
    if (schema.description) { html += '<span class="muted small"> — ' + esc(schema.description) + '</span>'; }
    if (schema.enum) { html += ' <span class="chip">enum: ' + esc(schema.enum.join(' | ')) + '</span>'; }
    if (schema.properties) {
      var required = schema.required || [];
      html += '<div class="schema-tree">';
      Object.keys(schema.properties).forEach(function (k) {
        var prop = schema.properties[k];
        html += '<div class="schema-prop"><span class="schema-name">' + esc(k) + '</span>';
        if (required.indexOf(k) >= 0) { html += '<span class="required">*</span>'; }
        html += ' ' + renderSchemaTree(spec, prop, depth + 1, seen);
        if (prop && prop['x-refModel']) { html += ' <span class="chip chip-accent">refModel: ' + esc(prop['x-refModel']) + '</span>'; }
        if (prop && prop['x-dictCode']) { html += ' <span class="chip chip-accent">dict: ' + esc(prop['x-dictCode']) + '</span>'; }
        html += '</div>';
      });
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

  function renderNav() {
    var ops = filteredOps();
    var groups = {};
    ops.forEach(function (o) {
      o.tags.forEach(function (t) {
        if (!groups[t]) { groups[t] = []; }
        groups[t].push(o);
      });
    });
    var nav = $('nav');
    if (!ops.length) { nav.innerHTML = '<div class="empty">无匹配接口</div>'; return; }
    var html = '';
    Object.keys(groups).forEach(function (tag) {
      html += '<div class="tag-group">';
      html += '<div class="tag-title" data-tag="' + esc(tag) + '"><span>' + esc(tag) + '</span><span class="muted small">' + groups[tag].length + '</span></div>';
      groups[tag].forEach(function (o) {
        html += '<a class="op' + (state.activeKey === o.key ? ' active' : '') + '" data-key="' + esc(o.key) + '">' +
          '<span class="badge ' + esc(o.method) + '">' + esc(o.method) + '</span>' +
          '<span class="path' + (o.deprecated ? ' deprecated' : '') + '">' + esc(o.path) + '</span></a>';
      });
      html += '</div>';
    });
    nav.innerHTML = html;
    nav.querySelectorAll('.op').forEach(function (el) {
      el.addEventListener('click', function () {
        selectOperation(el.getAttribute('data-key'), true);
      });
    });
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
      } else {
        html += '<div class="muted small">暂不支持自动注入的类型：' + esc(type) + '</div>';
      }
      html += '</div>';
    });
    html += '<div class="auth-row"><label>手动 Bearer Token</label><input id="auth-manual-bearer" class="param-input" value="' + esc(state.auth.manualBearer || '') + '"/></div>';
    body.innerHTML = html;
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
  }

  function applyAuthToRequest(headers, urlObj, opSecurity) {
    // 先应用文档里声明的 securitySchemes（若有已填凭据）
    var schemes = securitySchemes();
    var required = opSecurity || (state.spec && state.spec.security) || [];
    var applied = false;
    function applyScheme(name) {
      var entry = state.auth[name];
      if (!entry || !entry.value) { return false; }
      var s = schemes[name] || {};
      if (s.type === 'apiKey') {
        if (s['in'] === 'query') { urlObj.searchParams.set(s.name, entry.value); }
        else { headers[s.name] = entry.value; }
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
      return false;
    }
    if (required && required.length) {
      for (var i = 0; i < required.length && !applied; i++) {
        var names = Object.keys(required[i]);
        for (var j = 0; j < names.length; j++) {
          if (applyScheme(names[j])) { applied = true; break; }
        }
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

  /* ---------- operation detail ---------- */

  function findOperation(key) {
    for (var i = 0; i < state.operations.length; i++) {
      if (state.operations[i].key === key) { return state.operations[i]; }
    }
    return null;
  }

  function mergedParameters(op) {
    var params = (op.parameters || []).slice();
    return params;
  }

  function renderOperationDetail(item) {
    var spec = state.spec;
    var op = item.op;
    var html = '<div class="op-card">';
    html += '<div class="op-head"><span class="badge ' + esc(item.method) + '">' + esc(item.method) + '</span>' +
      '<span class="op-path">' + esc(item.path) + '</span>' +
      (op.deprecated ? '<span class="chip" style="color:#dc2626">deprecated</span>' : '') + '</div>';
    if (op.summary) { html += '<div class="op-summary">' + esc(op.summary) + '</div>'; }
    if (op.description) { html += '<div class="op-desc">' + esc(op.description) + '</div>'; }
    html += '<div class="meta-row">';
    (item.tags || []).forEach(function (t) { html += '<span class="chip chip-accent">' + esc(t) + '</span>'; });
    if (op.operationId) { html += '<span class="chip">operationId: ' + esc(op.operationId) + '</span>'; }
    if (op['x-operation']) { html += '<span class="chip">x-operation: ' + esc(op['x-operation']) + '</span>'; }
    if (op['x-idempotent'] !== undefined) { html += '<span class="chip">x-idempotent: ' + esc(op['x-idempotent']) + '</span>'; }
    html += '</div>';

    // parameters
    var params = mergedParameters(op);
    if (params.length) {
      html += '<div class="section-title">Parameters</div><table><thead><tr><th>Name</th><th>In</th><th>Type</th><th>Required</th><th>Description</th><th>Value</th></tr></thead><tbody>';
      params.forEach(function (p, idx) {
        var schema = p.schema || {};
        var extra = '';
        if (p['x-refModel']) { extra += ' <span class="chip chip-accent">refModel: ' + esc(p['x-refModel']) + '</span>'; }
        if (p['x-dictCode']) { extra += ' <span class="chip chip-accent">dict: ' + esc(p['x-dictCode']) + '</span>'; }
        var placeholder = p.example !== undefined ? String(p.example) : (schema.example !== undefined ? String(schema.example) : '');
        var input;
        if (schema.enum) {
          input = '<select class="param-input param-value" data-in="' + esc(p.in) + '" data-name="' + esc(p.name) + '"><option value="">--</option>' +
            schema.enum.map(function (v) { return '<option value="' + esc(v) + '">' + esc(v) + '</option>'; }).join('') + '</select>';
        } else if (schema.type === 'boolean') {
          input = '<select class="param-input param-value" data-in="' + esc(p.in) + '" data-name="' + esc(p.name) + '"><option value="">--</option><option value="true">true</option><option value="false">false</option></select>';
        } else {
          input = '<input class="param-input param-value" data-in="' + esc(p.in) + '" data-name="' + esc(p.name) + '" value="' + esc(placeholder) + '"/>';
        }
        html += '<tr><td><b>' + esc(p.name) + '</b></td><td>' + esc(p.in) + '</td><td>' + esc(schemaType(spec, schema)) + '</td>' +
          '<td>' + (p.required || p.in === 'path' ? '是' : '否') + '</td>' +
          '<td>' + esc(p.description || '') + extra + '</td><td>' + input + '</td></tr>';
      });
      html += '</tbody></table>';
    }

    // requestBody
    if (op.requestBody) {
      var content = op.requestBody.content || {};
      var cts = Object.keys(content);
      var ct = cts[0] || 'application/json';
      var rbSchema = (content[ct] || {}).schema || {};
      html += '<div class="section-title">Request Body' + (op.requestBody.required ? ' <span class="required">*</span>' : '') + '</div>';
      if (op.requestBody.description) { html += '<div class="muted small">' + esc(op.requestBody.description) + '</div>'; }
      if (cts.length > 1) {
        html += '<select id="rb-content-type" class="param-input" style="max-width:280px;margin:6px 0">' +
          cts.map(function (c) { return '<option value="' + esc(c) + '">' + esc(c) + '</option>'; }).join('') + '</select>';
      } else {
        html += '<div class="chip">' + esc(ct) + '</div>';
      }
      html += '<div class="small muted" style="margin:6px 0">Schema: ' + renderSchemaTree(spec, rbSchema, 0, {}) + '</div>';
      var sample = sampleFromSchema(spec, rbSchema, 0);
      var sampleText = sample === null ? '' : safeJson(sample);
      html += '<textarea id="rb-body" class="param-input" placeholder="请求体 JSON">' + esc(sampleText) + '</textarea>';
    }

    // responses
    var responses = op.responses || {};
    html += '<div class="section-title">Responses</div><table><thead><tr><th>Code</th><th>Description</th><th>Schema</th></tr></thead><tbody>';
    Object.keys(responses).forEach(function (code) {
      var r = responses[code] || {};
      var rSchema = '';
      if (r.content) {
        var rct = Object.keys(r.content)[0];
        if (rct && r.content[rct].schema) { rSchema = renderSchemaTree(spec, r.content[rct].schema, 0, {}); }
      } else if (r.schema) {
        rSchema = renderSchemaTree(spec, r.schema, 0, {});
      }
      html += '<tr><td><b>' + esc(code) + '</b></td><td>' + esc(r.description || '') + '</td><td>' + rSchema + '</td></tr>';
    });
    html += '</tbody></table>';

    // try it out
    html += '<div class="try-bar"><button id="btn-try" class="btn btn-primary">Try it out</button>' +
      '<button id="btn-curl" class="btn">生成 cURL</button>' +
      '<button id="btn-clear" class="btn">清空</button></div>';
    html += '<div id="try-params" class="hidden" style="margin:8px 0">' +
      '<label class="small muted">Server</label>' +
      '<input id="try-server" class="param-input" style="margin-top:4px" value="' + esc(defaultServer()) + '"/>' +
      '<label class="small muted" style="display:block;margin-top:8px">附加 Header（每行 key: value，可留空）</label>' +
      '<textarea id="try-headers" class="param-input" style="min-height:54px"></textarea></div>';
    html += '<div id="try-result"></div>';
    html += '</div>';

    $('detail').innerHTML = html;

    $('btn-try').addEventListener('click', function () { runTry(item); });
    $('btn-curl').addEventListener('click', function () { showCurl(item); });
    $('btn-clear').addEventListener('click', function () {
      $('try-result').innerHTML = '';
      var rb = $('rb-body'); if (rb) { rb.value = ''; }
      document.querySelectorAll('.param-value').forEach(function (el) { el.value = ''; });
    });
  }

  function defaultServer() {
    var servers = state.spec.servers || [];
    if (servers.length && servers[0].url) { return servers[0].url; }
    // 相对文档地址推导 origin
    return location.origin;
  }

  function collectInputs(item) {
    var values = { path: {}, query: {}, header: {}, cookie: {} };
    document.querySelectorAll('.param-value').forEach(function (el) {
      var v = el.value;
      if (v !== '') { values[el.getAttribute('data-in')][el.getAttribute('data-name')] = v; }
    });
    var rb = $('rb-body');
    var body = rb ? rb.value : '';
    var ctSel = $('rb-content-type');
    var ct = ctSel ? ctSel.value : (item.op.requestBody && item.op.requestBody.content ? Object.keys(item.op.requestBody.content)[0] : 'application/json');
    if (!ct) { ct = 'application/json'; }
    var extraHeaders = [];
    var eh = $('try-headers');
    if (eh && eh.value) {
      eh.value.split(/\r?\n/).forEach(function (line) {
        var i = line.indexOf(':');
        if (i > 0) { extraHeaders.push([line.slice(0, i).trim(), line.slice(i + 1).trim()]); }
      });
    }
    return { values: values, body: body, contentType: ct, extraHeaders: extraHeaders };
  }

  function buildRequest(item) {
    var server = ($('try-server') && $('try-server').value) || defaultServer();
    server = server.replace(/\/$/, '');
    var path = item.path;
    var inputs = collectInputs(item);
    Object.keys(inputs.values.path).forEach(function (k) {
      path = path.replace(new RegExp('\\{' + k.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '\\}', 'g'), encodeURIComponent(inputs.values.path[k]));
    });
    var urlStr = /^https?:\/\//i.test(server) ? server + path : server + path;
    var urlObj = new URL(urlStr, location.origin);
    Object.keys(inputs.values.query).forEach(function (k) {
      urlObj.searchParams.set(k, inputs.values.query[k]);
    });
    var headers = {};
    Object.keys(inputs.values.header).forEach(function (k) { headers[k] = inputs.values.header[k]; });
    inputs.extraHeaders.forEach(function (kv) { headers[kv[0]] = kv[1]; });
    var method = item.method.toUpperCase();
    var body = null;
    if (!['GET', 'HEAD'].includes(method) && inputs.body !== '') {
      body = inputs.body;
      if (inputs.contentType.indexOf('json') >= 0) {
        headers['Content-Type'] = headers['Content-Type'] || inputs.contentType;
      } else {
        headers['Content-Type'] = headers['Content-Type'] || inputs.contentType;
      }
    }
    applyAuthToRequest(headers, urlObj, item.op.security);
    return { url: urlObj.toString(), method: method, headers: headers, body: body, contentType: inputs.contentType };
  }

  function curlCommand(req) {
    var parts = ['curl -X ' + req.method + " '" + req.url + "'"];
    Object.keys(req.headers).forEach(function (k) {
      parts.push("-H '" + k + ': ' + String(req.headers[k]).replace(/'/g, "'\\''") + "'");
    });
    if (req.body) {
      parts.push("--data-raw '" + req.body.replace(/'/g, "'\\''") + "'");
    }
    return parts.join(' \\\n  ');
  }

  function showCurl(item) {
    var req = buildRequest(item);
    $('try-result').innerHTML = '<div class="resp-box"><div class="resp-head"><b>cURL</b></div><pre class="code">' + esc(curlCommand(req)) + '</pre></div>';
  }

  async function runTry(item) {
    var req = buildRequest(item);
    var resultBox = $('try-result');
    resultBox.innerHTML = '<div class="resp-box"><div class="resp-head"><b>发送中…</b></div></div>';
    var started = performance.now();
    try {
      var fetchOpts = { method: req.method, headers: req.headers };
      if (req.body !== null && req.body !== undefined && req.body !== '') { fetchOpts.body = req.body; }
      var res = await fetch(req.url, fetchOpts);
      var ms = Math.round(performance.now() - started);
      var text = await res.text();
      var pretty = text;
      try { pretty = JSON.stringify(JSON.parse(text), null, 2); } catch (e) { /* not json */ }
      var respHeaders = [];
      res.headers.forEach(function (v, k) { respHeaders.push(k + ': ' + v); });
      var html = '<div class="resp-box"><div class="resp-head">' +
        '<span class="badge ' + (res.ok ? 'post' : 'delete') + '">' + res.status + ' ' + esc(res.statusText) + '</span>' +
        '<span class="chip">耗时 ' + ms + ' ms</span>' +
        '<span class="chip">' + esc(req.method) + ' ' + esc(req.url) + '</span></div>' +
        '<div class="section-title" style="padding:8px 12px 0">Response Body</div>' +
        '<pre class="code">' + esc(pretty) + '</pre>' +
        '<div class="section-title" style="padding:8px 12px 0">Response Headers</div>' +
        '<pre class="code">' + esc(respHeaders.join('\n')) + '</pre>' +
        '<div class="section-title" style="padding:8px 12px 0">Request cURL</div>' +
        '<pre class="code">' + esc(curlCommand(req)) + '</pre></div>';
      resultBox.innerHTML = html;
    } catch (e) {
      resultBox.innerHTML = '<div class="resp-box"><div class="resp-head"><span class="badge delete">ERROR</span><span>' + esc(e.message || String(e)) + '</span></div>' +
        '<pre class="code">' + esc('请求失败：可能是跨域(CORS)或网络不可达。\n' + curlCommand(req)) + '</pre></div>';
    }
  }

  /* ---------- models ---------- */

  function renderModels() {
    var panel = $('models-panel');
    if (!state.modelsOpen) { panel.classList.add('hidden'); return; }
    var schemas = state.spec.components.schemas || {};
    var names = Object.keys(schemas);
    var html = '<div class="section-title" style="margin-top:0">Models (' + names.length + ')</div>';
    if (!names.length) { html += '<div class="muted">文档没有 components.schemas。</div>'; }
    names.forEach(function (name) {
      var s = schemas[name] || {};
      html += '<div class="model-card"><div class="model-name">' + esc(name) + '</div>';
      if (s.description) { html += '<div class="muted small">' + esc(s.description) + '</div>'; }
      if (s['x-module']) { html += '<div class="meta-row"><span class="chip">module: ' + esc(s['x-module']) + '</span></div>'; }
      html += '<div>' + renderSchemaTree(state.spec, s, 0, {}) + '</div></div>';
    });
    panel.innerHTML = html;
    panel.classList.remove('hidden');
  }

  /* ---------- navigation / boot ---------- */

  function selectOperation(key, pushHash) {
    state.activeKey = key;
    var item = findOperation(key);
    if (!item) { return; }
    renderNav();
    $('models-panel').classList.add('hidden');
    renderOperationDetail(item);
    if (pushHash) {
      var target = '#op=' + encodeURIComponent(key);
      if (location.hash !== target) { history.replaceState(null, '', target); }
    }
  }

  function selectFromHash() {
    var h = location.hash || '';
    if (h.indexOf('#op=') === 0) {
      var key = decodeURIComponent(h.slice(4));
      if (findOperation(key)) { selectOperation(key, false); return; }
    }
    if (state.operations.length) { selectOperation(state.operations[0].key, false); }
  }

  async function loadAndRender(url, keepHash) {
    var status = $('detail');
    status.innerHTML = '<div class="empty">加载文档中…</div>';
    try {
      var raw = await fetchSpec(url);
      state.spec = normalizeSpec(raw);
      state.specUrl = url;
      state.operations = buildOperations(state.spec);
      state.activeKey = '';
      document.title = (state.spec.info.title || 'API 文档') + ' - API Docs';
      $('doc-title').textContent = state.spec.info.title || 'API 文档';
      $('doc-version').textContent = (state.spec.info.version ? 'v' + state.spec.info.version : '') + ' · ' + state.spec.openapi;
      $('spec-url').value = url;
      renderNav();
      renderModels();
      if (!keepHash) { location.hash = ''; }
      selectFromHash();
    } catch (e) {
      state.spec = null;
      state.operations = [];
      renderNav();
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
    $('auth-btn').addEventListener('click', openModal);
    $('auth-close').addEventListener('click', closeModal);
    $('auth-save').addEventListener('click', applyAuthFromModal);
    $('auth-clear').addEventListener('click', function () {
      state.auth = {}; saveAuth(); renderAuth();
    });
    $('auth-modal').addEventListener('click', function (e) {
      if (e.target === $('auth-modal')) { closeModal(); }
    });
    $('models-btn').addEventListener('click', function () {
      state.modelsOpen = !state.modelsOpen;
      renderModels();
    });
    $('theme-btn').addEventListener('click', function () {
      document.body.classList.toggle('dark');
      try { localStorage.setItem('zmeta_openapi_theme', document.body.classList.contains('dark') ? 'dark' : 'light'); } catch (e) { /* ignore */ }
    });
    window.addEventListener('hashchange', function () {
      if (location.hash.indexOf('#op=') === 0) { selectFromHash(); }
    });
  }

  async function boot() {
    try {
      if (localStorage.getItem('zmeta_openapi_theme') === 'dark') { document.body.classList.add('dark'); }
    } catch (e) { /* ignore */ }
    bindEvents();
    var url = defaultSpecUrl();
    // 若未显式给出 spec URL，优先从后端引导配置取默认值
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
})();
