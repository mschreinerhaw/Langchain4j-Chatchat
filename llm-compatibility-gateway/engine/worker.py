"""Authenticated loopback. Node supplies one validated configuration snapshot per call."""
import asyncio
import ssl
import os
import secrets
import socket
from contextlib import suppress

import httpx
import litellm
import uvicorn
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, StreamingResponse
from openai import AsyncOpenAI

litellm.telemetry = False
litellm.turn_off_message_logging = True
app = FastAPI(openapi_url=None, docs_url=None, redoc_url=None)


async def frames(stream, client):
    try:
        async for chunk in stream:
            yield "data: " + chunk.model_dump_json(exclude_none=True) + "\n\n"
        yield "data: [DONE]\n\n"
    except Exception:
        yield 'data: {"error":{"code":"engine_stream_error"}}\n\n'
    finally:
        await client.close()


async def disconnect(request):
    while (await request.receive())["type"] != "http.disconnect":
        pass


@app.post("/chat")
async def chat(request: Request):
    if not secrets.compare_digest(request.headers.get("authorization", ""), "Bearer " + os.environ["ENGINE_TOKEN"]):
        return JSONResponse({}, 403)
    route = await request.json()
    body = route["body"]
    model = body.pop("model")
    context = ssl.create_default_context(cadata=route.get("ca") or None)
    timeout = httpx.Timeout(None, connect=route["connectMs"] / 1000)
    client = AsyncOpenAI(api_key=route.get("key") or "unused", base_url=route["base"],
                         timeout=timeout, max_retries=0,
                         http_client=httpx.AsyncClient(verify=context, trust_env=False,
                                                       timeout=timeout, follow_redirects=False))
    watch = asyncio.create_task(disconnect(request))
    task = asyncio.create_task(litellm.acompletion(
        model="openai/" + model, custom_llm_provider="openai", api_base=route["base"],
        client=client, extra_headers=route["headers"], num_retries=0, **body))
    streaming = False
    try:
        done, _ = await asyncio.wait([task, watch], return_when=asyncio.FIRST_COMPLETED)
        if watch in done:
            task.cancel()
            with suppress(asyncio.CancelledError):
                await task
            return JSONResponse({}, 499)
        result = task.result()
        if body.get("stream"):
            streaming = True
            return StreamingResponse(frames(result, client), media_type="text/event-stream")
        return JSONResponse(result.model_dump(mode="json", exclude_none=True))
    except Exception as exc:
        status = getattr(exc, "status_code", None)
        return JSONResponse({"error": {"code": "engine_upstream_error"}},
                            status if isinstance(status, int) and 400 <= status <= 599 else 502)
    finally:
        watch.cancel()
        with suppress(asyncio.CancelledError):
            await watch
        if not streaming:
            await client.close()


if __name__ == "__main__":
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        print("READY", listener.getsockname()[1], flush=True)
        server = uvicorn.Server(uvicorn.Config(app, access_log=False, log_level="error", proxy_headers=False))
        server.run(sockets=[listener])
