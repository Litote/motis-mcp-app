#!/usr/bin/env bash
# Smoke test of the native executable in the Lambda runtime image (CI): catches missing native-image metadata (make trace).
# DynamoDB is DynamoDB Local, already listening on localhost:8000 with no table.
# Usage: ./gradlew :lambda:smokeTest, which mocks MOTIS and the SNCF feeds on MOCK_MOTIS_PORT, S3 (the bucket of the
# reports) on MOCK_S3_PORT (MockMotisServer.kt)
set -euo pipefail

bootstrap=$1
# the resvg library of the images, in lib/ of the function as in its zip
resvg=$2

# DynamoDB Local checks no signature, only that the request has one
dynamodb() {
  curl -sf http://localhost:8000 -H "X-Amz-Target: DynamoDB_20120810.$1" -H 'Content-Type: application/x-amz-json-1.0' \
    -H 'Authorization: AWS4-HMAC-SHA256 Credential=local/20260101/eu-west-3/dynamodb/aws4_request, SignedHeaders=host, Signature=local' \
    -d "$2"
}
dynamodb CreateTable '{"TableName":"city-stations","BillingMode":"PAY_PER_REQUEST",
  "AttributeDefinitions":[{"AttributeName":"pair","AttributeType":"S"}],
  "KeySchema":[{"AttributeName":"pair","KeyType":"HASH"}]}' > /dev/null
dynamodb CreateTable '{"TableName":"sncf-trains","BillingMode":"PAY_PER_REQUEST",
  "AttributeDefinitions":[{"AttributeName":"k","AttributeType":"S"}],
  "KeySchema":[{"AttributeName":"k","KeyType":"HASH"}]}' > /dev/null
dynamodb CreateTable '{"TableName":"bot-alerts","BillingMode":"PAY_PER_REQUEST",
  "AttributeDefinitions":[{"AttributeName":"owner","AttributeType":"S"},{"AttributeName":"number","AttributeType":"N"},
    {"AttributeName":"due","AttributeType":"S"},{"AttributeName":"nextAt","AttributeType":"N"}],
  "KeySchema":[{"AttributeName":"owner","KeyType":"HASH"},{"AttributeName":"number","KeyType":"RANGE"}],
  "GlobalSecondaryIndexes":[{"IndexName":"due","Projection":{"ProjectionType":"ALL"},
    "KeySchema":[{"AttributeName":"due","KeyType":"HASH"},{"AttributeName":"nextAt","KeyType":"RANGE"}]}]}' > /dev/null

# the MCP function (handler bootstrap), the refresh of the feeds (handler refresh) and the Mastodon bots (handler bot),
# with the same executable
run_function() {
  docker run -d --name "$1" -p "$2:8080" \
    --add-host=host.docker.internal:host-gateway \
    -e "MOTIS_BASE_URL=http://host.docker.internal:$MOCK_MOTIS_PORT/" \
    -e MOTIS_CITY_STATIONS_TABLE=city-stations \
    -e MOTIS_REPORTS_BUCKET=reports \
    -e MOTIS_SNCF_TRAINS_TABLE=sncf-trains \
    -e "MOTIS_SNCF_FEED_BASE_URL=http://host.docker.internal:$MOCK_MOTIS_PORT/sncf/" \
    -e MOTIS_BOT_TABLE=bot-state -e MOTIS_BOT_ALERTS_TABLE=bot-alerts \
    -e AWS_ENDPOINT_URL_SSM=http://127.0.0.1:1 \
    -e AWS_REGION=eu-west-3 -e AWS_ACCESS_KEY_ID=local -e AWS_SECRET_ACCESS_KEY=local \
    -e AWS_ENDPOINT_URL_DYNAMODB=http://host.docker.internal:8000 \
    -e "AWS_ENDPOINT_URL_S3=http://host.docker.internal:$MOCK_S3_PORT" \
    -v "$bootstrap:/var/runtime/bootstrap:ro" \
    -v "$resvg:/var/task/lib/libresvg.so:ro" \
    public.ecr.aws/lambda/provided:al2023 "$3"
}
# on a failure: the logs of the function, with the exception of a failed request
trap 'echo "--- logs of the function"; docker logs lambda 2>&1 | tail -60' ERR
run_function lambda 9000 bootstrap
run_function refresh 9001 refresh
run_function bot 9002 bot
sleep 3

# of two alerts due, the one past its expiry is deleted; the other is kept as it is, the bots not being read (no SSM here)
alert() {
  dynamodb PutItem '{"TableName":"bot-alerts","Item":{"owner":{"S":"none#alice"},"number":{"N":"'"$1"'"},"bot":{"S":"none"},
    "acct":{"S":"alice"},"status":{"S":"1"},"createdAt":{"N":"1"},"due":{"S":"1"},"nextAt":{"N":"1"},"expiresAt":{"N":"'"$2"'"},
    "content":{"S":"{\"type\":\"train\",\"train\":\"8414\",\"tripId\":\"t\",\"origin\":{\"name\":\"A\",\"stopId\":null,\"time\":1,\"zone\":null},\"destination\":{\"name\":\"B\",\"stopId\":null,\"time\":2,\"zone\":null}}"}}}' > /dev/null
}
alert 1 1
alert 2 4102444800
curl -sf -d '{"alerts":true}' http://localhost:9002/2015-03-31/functions/function/invocations | jq -e '. == {}'
dynamodb GetItem '{"TableName":"bot-alerts","Key":{"owner":{"S":"none#alice"},"number":{"N":"1"}}}' | jq -e 'has("Item") | not'
dynamodb GetItem '{"TableName":"bot-alerts","Key":{"owner":{"S":"none#alice"},"number":{"N":"2"}}}' | jq -e '.Item.nextAt.N == "1"'

# refresh of the three feeds into DynamoDB, train by train (the alerts feed of the mock has no alert)
for feed in trip-updates tracks alerts; do
  curl -sf -d "{\"feed\":\"$feed\"}" http://localhost:9001/2015-03-31/functions/function/invocations |
    jq -e --arg feed "$feed" '.feed == $feed and (.attributes > 0 or $feed == "alerts")'
done
dynamodb GetItem '{"TableName":"sncf-trains","Key":{"k":{"S":"meta"}}}' | jq -e '.Item.tuAt and .Item.trAt and .Item.alAt'
# trains written, not only meta and the states (state#tu/tr/al)
dynamodb Scan '{"TableName":"sncf-trains","Select":"COUNT","FilterExpression":"begins_with(#k, :p)",
  "ExpressionAttributeNames":{"#k":"k"},"ExpressionAttributeValues":{":p":{"S":"train#"}}}' | jq -e '.Count > 0'
# the state of the trains written of each feed, in the table too, without expiry
for state in tu tr al; do
  dynamodb GetItem "{\"TableName\":\"sncf-trains\",\"Key\":{\"k\":{\"S\":\"state#$state\"}}}" | jq -e '.Item.s.B and (.Item.expiresAt | not)'
done

# invoke <JSON-RPC body> [path of the endpoint]
invoke() {
  jq -n --arg body "$1" --arg path "${2:-/mcp}" '{version: "2.0", rawPath: $path, rawQueryString: "",
    headers: {host: "localhost", "content-type": "application/json",
      accept: "application/json, text/event-stream", "mcp-protocol-version": "2025-11-25"},
    requestContext: {http: {method: "POST", path: $path}}, body: $body, isBase64Encoded: false}' |
    curl -sf --data-binary @- http://localhost:9000/2015-03-31/functions/function/invocations
}

# ping (EmptyResult), sent by the clients to check the connection
invoke '{"jsonrpc":"2.0","id":0,"method":"ping"}' | jq -e '.statusCode == 200 and (.body | fromjson | .result == {})'
# the id of a request, a number or a string (another type of the SDK), in a result and in an error
invoke '{"jsonrpc":"2.0","id":"ping-1","method":"ping"}' | jq -e '.statusCode == 200 and (.body | fromjson | .id == "ping-1" and .result == {})'
invoke '{"jsonrpc":"2.0","id":"read-1","method":"resources/read","params":{"uri":"ui://motis/unknown.html"}}' |
  jq -e '.body | fromjson | .id == "read-1" and .error.code == -32602'
invoke '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}' |
  jq -e '.statusCode == 200 and (.body | fromjson | .result.tools | map(.name) | index("plan_journey"))'
invoke '{"jsonrpc":"2.0","id":2,"method":"resources/read","params":{"uri":"ui://motis/explorer.html"}}' |
  jq -e '.statusCode == 200 and (.body | fromjson | .result.contents[0].text | contains("<html"))'
# the view of Claude, not minified: another file of the native image
invoke '{"jsonrpc":"2.0","id":2,"method":"resources/read","params":{"uri":"ui://motis/app.html"}}' /mcp/claude |
  jq -e '.statusCode == 200 and (.body | fromjson | .result.contents[0].text | contains("<html"))'
# the templates of the former URIs of the view, and a JSON-RPC error (unknown resource): serialized in the native image
invoke '{"jsonrpc":"2.0","id":3,"method":"resources/templates/list","params":{}}' |
  jq -e '.statusCode == 200 and (.body | fromjson | .result.resourceTemplates | length == 2)'
invoke '{"jsonrpc":"2.0","id":4,"method":"resources/read","params":{"uri":"ui://motis/unknown.html"}}' |
  jq -e '.body | fromjson | .error.code == -32602'

# the stateless protocol (2026-07-28): no initialize, its version and client in each request, with a string id as ChatGPT
modern() {
  jq -n --arg method "$1" --arg name "${3:-}" --argjson params "$2" '
    {"io.modelcontextprotocol/protocolVersion": "2026-07-28", "io.modelcontextprotocol/clientCapabilities": {},
      "io.modelcontextprotocol/clientInfo": {name: "smoke-test", version: "1"}} as $meta |
    {version: "2.0", rawPath: "/mcp/chatgpt", rawQueryString: "",
      headers: ({host: "localhost", "content-type": "application/json", accept: "application/json, text/event-stream",
        "mcp-protocol-version": "2026-07-28", "mcp-method": $method} + (if $name == "" then {} else {"mcp-name": $name} end)),
      requestContext: {http: {method: "POST", path: "/mcp/chatgpt"}},
      body: ({jsonrpc: "2.0", id: "openai-mcp-discover", method: $method, params: ($params + {_meta: $meta})} | tojson), isBase64Encoded: false}' |
    curl -sf --data-binary @- http://localhost:9000/2015-03-31/functions/function/invocations
}
modern server/discover '{}' | jq -e '.statusCode == 200 and (.body | fromjson | .id == "openai-mcp-discover" and (.result.supportedVersions | index("2026-07-28") != null))'
modern tools/list '{}' | jq -e '.statusCode == 200 and (.body | fromjson | .result.tools | map(.name) | index("plan_journey"))'
modern resources/read '{"uri":"ui://motis/app.html"}' ui://motis/app.html |
  jq -e '.statusCode == 200 and (.body | fromjson | .result.contents[0].text | contains("<html"))'
modern tools/call '{"name":"data_sources","arguments":{}}' data_sources | jq -e '.statusCode == 200 and (.body | fromjson | .result.content | length > 0)'
modern resources/read '{"uri":"ui://motis/unknown.html"}' ui://motis/unknown.html | jq -e '.body | fromjson | .error.code == -32602'

# image of a departures board (GET /img/departures.png): the tool called in the process, the SVG rasterized by resvg
# (FFM downcalls of the native image), a PNG of 1200×630
jq -n '{version: "2.0", rawPath: "/img/departures.png", rawQueryString: "stopId=stop&lang=fr",
    headers: {host: "localhost"}, requestContext: {http: {method: "GET", path: "/img/departures.png"}}, isBase64Encoded: false}' |
  curl -sf --data-binary @- http://localhost:9000/2015-03-31/functions/function/invocations > /tmp/smoke-image.json
jq -c '{statusCode, body: (if .isBase64Encoded then "(binary)" else .body end)}' /tmp/smoke-image.json | cut -c1-300
jq -e '.statusCode == 200 and .isBase64Encoded and
  (.headers | with_entries(.key |= ascii_downcase) | .["content-type"] == "image/png")' /tmp/smoke-image.json
# decoded to a file first: head would close the pipe of base64, which pipefail turns into a failure (SIGPIPE, 141)
jq -r .body /tmp/smoke-image.json | base64 -d > /tmp/smoke-image.png
head -c 24 /tmp/smoke-image.png | od -An -tx1 | tr -d ' \n' | grep -q '^89504e470d0a1a0a0000000d49484452000004b000000276$'

# its text alternative, the day in French: the locales included in the native image (-H:IncludeLocales)
jq -n '{version: "2.0", rawPath: "/img/departures.txt", rawQueryString: "stopId=stop&lang=fr&at=2026-12-05T13:05:00Z",
    headers: {host: "localhost"}, requestContext: {http: {method: "GET", path: "/img/departures.txt"}}, isBase64Encoded: false}' |
  curl -sf --data-binary @- http://localhost:9000/2015-03-31/functions/function/invocations > /tmp/smoke-alt.json
jq -r .body /tmp/smoke-alt.json | head -1
jq -e '.statusCode == 200 and (.body | contains("sam. 5 déc."))' /tmp/smoke-alt.json

# page of a view without an assistant (GET /v/departures): written by the Lambda, its link preview the image of the board
# on the public host (x-forwarded-host, set by CloudFront)
jq -n '{version: "2.0", rawPath: "/v/departures", rawQueryString: "stop=Lyon&lang=fr",
    headers: {host: "abc.lambda-url.on.aws", "x-forwarded-host": "errance.example.org"},
    requestContext: {http: {method: "GET", path: "/v/departures"}}, isBase64Encoded: false}' |
  curl -sf --data-binary @- http://localhost:9000/2015-03-31/functions/function/invocations |
  jq -e '.statusCode == 200 and (.body | contains("<meta property=\"og:image\" content=\"https://errance.example.org/img/departures.png?stop=Lyon&amp;layout=card&amp;lang=fr&amp;at="))
    and (.body | contains("/viewer/viewer.js"))'

# journeys between cities: discovery of the stations kept in DynamoDB, then from station to station, read from it
journey='{"jsonrpc":"2.0","id":3,"method":"tools/call",
  "params":{"name":"plan_journey","arguments":{"from":"Paris","to":"Nantes","time":"2026-11-04T08:00:00Z"}}}'
invoke "$journey" | jq -e '.statusCode == 200 and (.body | fromjson | .result.isError | not)'
dynamodb Scan '{"TableName":"city-stations"}' | jq -e '.Count == 1 and (.Items[0].from.L | length == 2)'
invoke "$journey" | jq -e '.statusCode == 200 and (.body | fromjson | .result.structuredContent.nextPageCursor | startswith("stations:"))'

# a problem reported from a view, kept in the S3 bucket of the reports (the S3 client in the native image)
invoke '{"jsonrpc":"2.0","id":4,"method":"tools/call",
  "params":{"name":"report_problem","arguments":{"description":"smoke test","source":"departures"}}}' |
  jq -e '.statusCode == 200 and (.body | fromjson | .result.isError | not)'
s3_requests=$(curl -sf "http://localhost:$MOCK_S3_PORT/requests")
echo "$s3_requests"
grep -qE '^PUT /reports/reports/[0-9]{4}/[0-9]{2}/[0-9]{2}/[^/]+\.json$' <<< "$s3_requests"
# the trains of the calls read without a warning
# (a negated command does not stop the script with set -e: failed explicitly)
if docker logs lambda 2>&1 | grep 'SNCF trains'; then exit 1; fi
if docker logs refresh 2>&1 | grep 'SNCF trains not published'; then exit 1; fi
