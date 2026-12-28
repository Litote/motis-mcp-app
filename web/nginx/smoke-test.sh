#!/usr/bin/env bash
# Smoke test of the web chat image (CI): headers of the app and of the sandbox, config.json rendered from the
# environment. Usage: web/nginx/smoke-test.sh <image>
set -euo pipefail

image=$1
container=$(docker run -d --rm -p 127.0.0.1::8080 -p 127.0.0.1::8081 \
  -e MCP_URL=https://mcp.example.org/mcp -e APP_ORIGIN=https://chat.example.org \
  -e SANDBOX_ORIGIN=https://sandbox.example.org -e APP_TITLE=Example -e LEGAL_PAGES=true \
  -e BOT='{"accounts": ["https://mastodon.example/@bot"]}' "$image")
# logs of the container on failure
trap 'status=$?; [ "$status" = 0 ] || docker logs "$container"; docker stop "$container" > /dev/null' EXIT
app=http://$(docker port "$container" 8080)
sandbox=http://$(docker port "$container" 8081)

for _ in $(seq 30); do curl -sf -o /dev/null "$app/" && break; sleep 1; done

fail() { echo "✗ $*" >&2; exit 1; }

curl -sf "$app/" | grep -q '<div id="root">' || fail "index.html"
curl -sfI "$app/" | grep -i '^content-security-policy:' | grep -q "connect-src 'self' https://openrouter.ai https://huggingface.co https://\*.hf.co https://mcp.example.org/mcp; frame-src https://sandbox.example.org;" \
  || fail "app CSP"
[ "$(curl -s -o /dev/null -w '%{http_code}' "$app/sandbox.html")" = 404 ] || fail "sandbox.html served by the app"
curl -sf "$app/viewer/viewer.js" -o /dev/null || fail "viewer.js"
# the module of the ONNX runtime (model in the browser): refused by the browsers if not served as JavaScript
mjs=$(docker exec "$container" sh -c 'cd /usr/share/nginx/html && ls assets/*.mjs') || fail "no .mjs asset"
for module in $mjs; do
  curl -sfI "$app/$module" | grep -qi '^content-type: text/javascript' || fail "content type of $module"
done
# pages of the views (no MCP server here: 502), embeddable, without the CSP of the chat
views=$(curl -sI "$app/v/departures?stop=x" | grep -i '^content-security-policy:') || fail "views CSP missing"
echo "$views" | grep -q "frame-ancestors \*" || fail "views CSP: $views"
echo "$views" | grep -q "openrouter" && fail "views CSP of the chat: $views"
[ "$(curl -sI "$app/v/departures?stop=x" | grep -ci '^content-security-policy:')" = 1 ] || fail "views: several CSP"
# pushes of the Mastodon bots: posted to the MCP server (none here: 502), nothing else
[ "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$app/bot/push/x")" = 502 ] || fail "bot push not proxied"
[ "$(curl -s -o /dev/null -w '%{http_code}' "$app/bot/push/x")" = 403 ] || fail "bot push GET"

curl -sf "$sandbox/config.json" | jq -e '.mcpUrl == "https://mcp.example.org/mcp"
  and .sandboxUrl == "https://sandbox.example.org/sandbox.html" and .hostOrigins == ["https://chat.example.org"]
  and .title == "Example" and .legalPages == true and .bot.accounts == ["https://mastodon.example/@bot"]' > /dev/null \
  || fail "config.json"

# njs: domains of the csp query parameter, invalid entries dropped
csp=$(jq -rn '{resourceDomains: ["https://tiles.example.org", "https://x.org;evil"]} | tojson | @uri')
header=$(curl -sfI "$sandbox/sandbox.html?csp=$csp" | grep -i '^content-security-policy:') || fail "sandbox CSP missing"
echo "$header" | grep -q "img-src 'self' data: blob: https://tiles.example.org;" || fail "sandbox CSP: $header"
echo "$header" | grep -q "evil" && fail "sandbox CSP not sanitized: $header"
[ "$(curl -s -o /dev/null -w '%{http_code}' "$sandbox/index.html")" = 404 ] || fail "index.html served by the sandbox"

echo "✓ web chat image"
