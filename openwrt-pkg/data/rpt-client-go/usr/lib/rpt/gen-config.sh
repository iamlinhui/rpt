#!/bin/sh
# Generate /etc/rpt/client.yml from UCI config /etc/config/rpt.
# Called by /etc/init.d/rpt-client before starting the daemon.
# Cert paths are relative names; the binary resolves them against the
# config file's directory (/etc/rpt), so ca.crt/client.crt/pkcs8_client.key
# are expected to live alongside this generated client.yml in /etc/rpt/.

CONF_DIR=/etc/rpt
CONF="$CONF_DIR/client.yml"

mkdir -p "$CONF_DIR"

. /lib/functions.sh

config_load rpt

yaml_str() {
	printf "'%s'" "$(printf '%s' "$1" | sed "s/'/''/g")"
}

# config_get <var> <section> <option> <default>  -- sets <var> in the current
# shell (it does NOT print), so call it directly, not via $(...).
config_get SERVER_IP     main server_ip    ""
config_get SERVER_PORT   main server_port  "6167"
config_get CLIENT_KEY    main client_key   ""
config_get TUNNEL_COUNT  main tunnel_count "4"
config_get HIGH_WATER    main high_water   "262144"
config_get LOW_WATER     main low_water    "65536"
config_get CAPACITY      main capacity     "4194304"
config_get BUFFER_LIMIT  main buffer_limit "0"

emit_tunnel() {
	local section="$1"
	local enabled proxy_type local_ip local_port remote_port domain token description
	config_get_bool enabled "$section" enabled 1
	[ "$enabled" = "1" ] || return

	config_get proxy_type  "$section" proxy_type  ""
	config_get local_ip    "$section" local_ip    ""
	config_get local_port  "$section" local_port  ""
	config_get remote_port "$section" remote_port ""
	config_get domain      "$section" domain      ""
	config_get token       "$section" token       ""
	config_get description "$section" description ""
	[ -z "$proxy_type" ] && return

	echo "  - proxyType: $proxy_type"
	# TCP/UDP -> localIp+localPort+remotePort;
	# HTTP -> localIp+localPort+domain(+token), NO remotePort (reuses server HTTP port);
	# SOCKS5 -> remotePort(+token), NO localIp/localPort (target is dynamic).
	case "$proxy_type" in
		TCP|UDP|HTTP)
			[ -n "$local_ip" ]   && echo "    localIp: $(yaml_str "$local_ip")"
			[ -n "$local_port" ] && echo "    localPort: $local_port"
			;;
	esac
	case "$proxy_type" in
		TCP|UDP|SOCKS5)
			[ -n "$remote_port" ] && echo "    remotePort: $remote_port"
			;;
	esac
	[ "$proxy_type" = "HTTP" ] && [ -n "$domain" ] && echo "    domain: $(yaml_str "$domain")"
	case "$proxy_type" in
		HTTP|SOCKS5)
			[ -n "$token" ] && echo "    token: $(yaml_str "$token")"
			;;
	esac
	[ -n "$description" ] && echo "    description: $(yaml_str "$description")"
}

{
	echo "serverIp: $(yaml_str "$SERVER_IP")"
	echo "serverPort: ${SERVER_PORT:-6167}"
	echo "clientCaPath: ca.crt"
	echo "clientCertPath: client.crt"
	echo "clientKeyPath: pkcs8_client.key"
	echo "clientKey: $(yaml_str "$CLIENT_KEY")"
	echo "tunnelCount: ${TUNNEL_COUNT:-4}"
	echo "highWater: ${HIGH_WATER:-262144}"
	echo "lowWater: ${LOW_WATER:-65536}"
	echo "capacity: ${CAPACITY:-4194304}"
	[ -n "$BUFFER_LIMIT" ] && echo "bufferLimit: $BUFFER_LIMIT"
	echo "config:"
	config_foreach emit_tunnel tunnel
} > "$CONF"

exit 0
