# Demo

The web chat of the [demo site](https://errance.litote.org/) is a static page using the server, for users without an MCP
Apps client. The agent runs in the browser, with either model:

- **in the browser**, without an account: a small model fine-tuned for the tools of the server
  ([LFM2.5-350M](https://huggingface.co/Litote/LFM2.5-350M-motis-ONNX), 260 MB downloaded the first time, needs WebGPU
  with `shader-f16`). OpenRouter can take over when it fails, if the user wants it;
- **from [OpenRouter](https://openrouter.ai)**, with the user's own account (free models are available, 50 requests per
  day without credits).

How it works:

- **Agent loop in the browser**: the model (streamed) calls the tools of the MCP server (Streamable HTTP,
  directly from the browser), until it answers. Chat UI: [assistant-ui](https://www.assistant-ui.com).
- **Views**: rendered with the ext-apps `AppBridge` in a double-iframe sandbox served from **another origin** than the
  chat, so that a view cannot reach the chat (and the key). The CSP of the sandbox is built per view from its
  `_meta.ui.csp` (`web/sandbox-csp.cjs`, shared by the Vite dev server and the CloudFront Function).
- **OpenRouter key**: kept in `sessionStorage`, only sent to openrouter.ai; the chat has a strict CSP (scripts of the app only).
- **Models of OpenRouter**: the free models able to call tools, and the recent models of the major providers ("All models" lists the
  others). Default: the best free model of the evaluation ([web/eval](web/eval/README.md)) still free on OpenRouter,
  chosen from its scores (`web/src/model-scores.json`); free models fall back on the next ones when their provider is
  rate limited.
- **Loading**: the home page loads React only; the chat (assistant-ui, markdown, MCP client) is loaded when it opens, the
  AppBridge with the first view, the model in the browser when it is chosen.
- **Fullscreen**: requested by a view (⤢), left with Close or Escape (handled by the views as well, the keyboard focus
  being in their frame).
```bash
# MCP server on http://localhost:3001/mcp (stateless HTTP mode, localhost)
MOTIS_APP_CONTACT=you@example.org docker/build/install/motis-mcp-app/bin/motis-mcp-app --http --port 3001
cd web && npm ci && npm run dev   # http://localhost:5173 (the sandbox is served on http://127.0.0.1:5173)
npm test
```

To test the views without a model (no OpenRouter key), open http://localhost:5173/dev.html (dev server only): pick a
tool, type its arguments in JSON and call it; its view is rendered as in the chat, the view's own tool calls go to the
server.

Deployment: Docker image (nginx), see [Self-hosting](docs/SELF-HOSTING.md#web-chat-image), or S3 + CloudFront, see
[AWS deployment](docs/AWS-DEPLOYMENT.md#web-chat).