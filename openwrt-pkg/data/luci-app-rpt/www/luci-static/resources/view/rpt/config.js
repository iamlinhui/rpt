'use strict';
'require view';
'require form';
'require rpc';
'require fs';
'require poll';
'require ui';

var callServiceList = rpc.declare({
	object: 'service',
	method: 'list',
	params: ['name'],
	expect: { '': {} }
});

function getServiceStatus() {
	return L.resolveDefault(callServiceList('rpt-client'), {}).then(function(res) {
		var running = false;
		var pid = null;
		var svc = res && res['rpt-client'];
		var instances = svc && svc.instances;

		if (instances) {
			var keys = Object.keys(instances);
			for (var i = 0; i < keys.length; i++) {
				var inst = instances[keys[i]];
				if (inst && inst.running) {
					running = true;
					pid = inst.pid || null;
					break;
				}
			}
		}

		return {
			running: running,
			pid: pid
		};
	});
}

function renderStatusContent(status) {
	if (status && status.running) {
		var label = status.pid
			? _('RUNNING') + ' (PID: ' + status.pid + ')'
			: _('RUNNING');
		return E('span', {
			style: 'display:inline-block;padding:2px 8px;border-radius:3px;font-weight:bold;color:#155724;background:#d4edda;'
		}, label);
	}

	return E('span', {
		style: 'display:inline-block;padding:2px 8px;border-radius:3px;font-weight:bold;color:#721c24;background:#f8d7da;'
	}, _('NOT RUNNING'));
}

return view.extend({
	load: function() {
		return getServiceStatus();
	},

	render: function(initialStatus) {
		var m, s, o, ts;
		var statusBadge = E('span', { id: 'rpt-service-status' }, [
			renderStatusContent(initialStatus)
		]);

		function refreshStatus() {
			return getServiceStatus().then(function(status) {
				var el = document.getElementById('rpt-service-status');
				if (el) {
					el.innerHTML = '';
					el.appendChild(renderStatusContent(status));
				}
			});
		}

		function execServiceAction(action) {
			return fs.exec('/etc/init.d/rpt-client', [action]).then(function(res) {
				if (res && res.code !== 0) {
					ui.addNotification(null, E('p', _('Service action failed: %s').format(res.stderr || res.stdout || ('exit ' + res.code))), 'error');
				}
				return new Promise(function(resolve) {
					setTimeout(resolve, 600);
				}).then(refreshStatus);
			}).catch(function(err) {
				ui.addNotification(null, E('p', _('Unable to execute service command: %s').format(err.message || err)), 'error');
			});
		}

		var statusSection = E('div', { 'class': 'cbi-section' }, [
			E('h3', {}, _('Service Status')),
			E('div', {
				'class': 'cbi-section-node',
				style: 'display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:10px;padding:10px 0;'
			}, [
				E('div', { style: 'display:flex;align-items:center;gap:10px;' }, [
					E('strong', {}, _('RPT Client') + ':'),
					statusBadge
				]),
				E('div', { style: 'display:flex;gap:8px;flex-wrap:wrap;' }, [
					E('button', {
						'class': 'btn cbi-button cbi-button-apply',
						'type': 'button',
						'click': ui.createHandlerFn(this, function() {
							return execServiceAction('start');
						})
					}, _('Start')),
					E('button', {
						'class': 'btn cbi-button cbi-button-action',
						'type': 'button',
						'click': ui.createHandlerFn(this, function() {
							return execServiceAction('restart');
						})
					}, _('Restart')),
					E('button', {
						'class': 'btn cbi-button cbi-button-reset',
						'type': 'button',
						'click': ui.createHandlerFn(this, function() {
							return execServiceAction('stop');
						})
					}, _('Stop'))
				])
			])
		]);

		poll.add(refreshStatus, 5);

		m = new form.Map('rpt', _('RPT Client'),
			_('Configure the RPT reverse proxy client, server connection, and proxy tunnels.'));

		s = m.section(form.NamedSection, 'main', 'rpt', _('Server Settings'));
		s.anonymous = true;
		s.addremove = false;

		s.tab('general', _('General Settings'));
		s.tab('advanced', _('Advanced Settings'));

		o = s.taboption('general', form.Flag, 'enabled', _('Enable'));
		o.rmempty = false;

		o = s.taboption('general', form.Value, 'server_ip', _('Server Address'));
		o.datatype = 'host';
		o.placeholder = 'example.com';

		o = s.taboption('general', form.Value, 'server_port', _('Server Port'));
		o.datatype = 'port';
		o.default = '6167';
		o.placeholder = '6167';

		o = s.taboption('general', form.Value, 'client_key', _('Client Key'));
		o.password = true;
		o.placeholder = _('Client key issued by the server');

		o = s.taboption('general', form.Value, 'tunnel_count', _('Tunnel Connections'));
		o.datatype = 'uinteger';
		o.default = '4';
		o.placeholder = '4';

		o = s.taboption('advanced', form.Value, 'high_water', _('High Watermark (bytes)'));
		o.datatype = 'uinteger';
		o.placeholder = '262144';

		o = s.taboption('advanced', form.Value, 'low_water', _('Low Watermark (bytes)'));
		o.datatype = 'uinteger';
		o.placeholder = '65536';

		o = s.taboption('advanced', form.Value, 'capacity', _('Capacity Warning (bytes)'));
		o.datatype = 'uinteger';
		o.placeholder = '4194304';

		o = s.taboption('advanced', form.Value, 'buffer_limit', _('Hard Buffer Limit (bytes)'));
		o.datatype = 'uinteger';
		o.placeholder = '0';
		o.description = _('0 uses 8x capacity.');

		ts = m.section(form.GridSection, 'tunnel', _('Proxy Tunnels'),
			_('Each tunnel forwards traffic from the server to a local service or provides a SOCKS5 proxy.'));
		ts.addremove = true;
		ts.anonymous = true;
		ts.sortable = true;
		ts.nodescriptions = true;

		o = ts.option(form.Flag, 'enabled', _('Enable'));
		o.default = '1';
		o.editable = true;
		o.rmempty = false;

		o = ts.option(form.ListValue, 'proxy_type', _('Type'));
		o.value('TCP', 'TCP');
		o.value('UDP', 'UDP');
		o.value('HTTP', 'HTTP');
		o.value('SOCKS5', 'SOCKS5');
		o.default = 'TCP';

		o = ts.option(form.Value, 'local_ip', _('Local IP'));
		o.datatype = 'host';
		o.default = '127.0.0.1';
		o.placeholder = '127.0.0.1';
		o.depends('proxy_type', 'TCP');
		o.depends('proxy_type', 'UDP');
		o.depends('proxy_type', 'HTTP');

		o = ts.option(form.Value, 'local_port', _('Local Port'));
		o.datatype = 'port';
		o.placeholder = '22';
		o.depends('proxy_type', 'TCP');
		o.depends('proxy_type', 'UDP');
		o.depends('proxy_type', 'HTTP');

		o = ts.option(form.Value, 'remote_port', _('Remote Port'));
		o.datatype = 'port';
		o.placeholder = '6022';
		o.depends('proxy_type', 'TCP');
		o.depends('proxy_type', 'UDP');
		o.depends('proxy_type', 'SOCKS5');

		o = ts.option(form.Value, 'domain', _('Domain'));
		o.placeholder = 'app.example.com';
		o.depends('proxy_type', 'HTTP');

		o = ts.option(form.Value, 'token', _('Token'));
		o.password = true;
		o.modalonly = true;
		o.depends('proxy_type', 'HTTP');
		o.depends('proxy_type', 'SOCKS5');

		o = ts.option(form.Value, 'description', _('Description'));
		o.placeholder = _('Optional note');

		return m.render().then(function(mapEl) {
			return E('div', {}, [
				statusSection,
				mapEl
			]);
		});
	}
});
