"""The agent's HTTP API (see API.md)."""

import logging
import os
import tempfile

from aiohttp import web

from . import auth, build, compose, docker, host, usage
from . import exec as terminal
from .accounts import Accounts
from .check import Checks
from .errors import (
    AgentError,
    BadRequest,
    InvalidCompose,
    NotFound,
    PolicyViolation,
    TooLarge,
)
from .labs import Labs
from .sessions import Sessions

LOGGER = logging.getLogger(__name__)
CONFIG = web.AppKey("config", object)
LABS = web.AppKey("labs", Labs)
FINGERPRINT = web.AppKey("fingerprint", str)
CHECKS = web.AppKey("checks", Checks)
ACCOUNTS = web.AppKey("accounts", Accounts)
SESSIONS = web.AppKey("sessions", Sessions)


@web.middleware
async def errors(request, handler):
    try:
        return await handler(request)
    except AgentError as e:
        if e.status >= 500:
            LOGGER.warning("%s %s: %s %s", request.method, request.path, e.message, e.details[-3:])
        return e.response()
    except web.HTTPRequestEntityTooLarge:
        return TooLarge("Request body too large").response()
    except web.HTTPException as e:
        if e.status >= 400:
            code = "not_found" if e.status == 404 else "bad_request"
            return web.json_response({"error": {"code": code, "message": e.reason, "details": []}}, status=e.status)
        raise


async def body(request):
    try:
        data = await request.json()
    except web.HTTPRequestEntityTooLarge:
        raise TooLarge("Request body too large")
    except (ValueError, UnicodeDecodeError):
        raise BadRequest("The body must be JSON")
    if not isinstance(data, dict):
        raise BadRequest("The body must be a JSON object")
    return data


def labs_of(request):
    return request.app[LABS]


async def healthz(request):
    return web.json_response({"status": "ok"})


async def health(request):
    return web.json_response(await host.health(request.app[CONFIG], request.app[FINGERPRINT], labs_of(request)))


async def stats(request):
    return web.json_response(await host.stats(request.app[CONFIG]))


async def container_stats(request):
    return web.json_response({"containers": await usage.containers(request.app[CONFIG])})


async def list_images(request):
    return web.json_response({"images": await host.images(request.app[CONFIG])})


async def check_images(request):
    present, missing = await labs_of(request).missing_images(host.require_images(await body(request)))
    return web.json_response({"present": present, "missing": missing})


async def load_images(request):
    config = request.app[CONFIG]
    result = await docker.stream_into(["load"], request.content.iter_chunked(1 << 20), config.load_timeout)
    if not result.ok:
        raise AgentError("docker load failed", result.tail(), status=502, code="docker_error")
    return web.json_response({"loaded": host.parse_loaded(result.out)})


async def build_image(request):
    return web.json_response(await build.build(request, request.app[CONFIG]))


async def remove_image(request):
    return web.json_response(await build.remove(request.app[CONFIG], request.query.get("ref")))


async def validate(request):
    config = request.app[CONFIG]
    data = await body(request)
    errors_, warnings, images, missing, limits = [], [], [], [], {}
    try:
        with tempfile.TemporaryDirectory(prefix="validate-", dir=config.data_dir) as directory:
            rewrite = compose.rewrite(data.get("compose"), "validate", directory, config, 22000,
                                      {"user": "u", "password": "p"})
            warnings, images, limits = rewrite.warnings, rewrite.images, rewrite.limits
            os.makedirs(os.path.join(directory, "files"), exist_ok=True)
            path = os.path.join(directory, "run.yaml")
            with open(path, "w", encoding="utf-8") as file:
                file.write(rewrite.yaml)
            result = await docker.run(["compose", "-p", "validate", "-f", path, "--project-directory", directory,
                                       "config", "-q"], config.cmd_timeout)
            if not result.ok:
                errors_ = result.tail(20)
            _, missing = await labs_of(request).missing_images(images)
    except (PolicyViolation, InvalidCompose) as e:
        errors_ = e.details or [e.message]
    return web.json_response({"valid": not errors_, "errors": errors_, "warnings": warnings,
                              "images": images, "missingImages": missing, "limits": limits})


async def list_labs(request):
    return web.json_response({"labs": await labs_of(request).list()})


async def put_lab(request):
    return web.json_response(await labs_of(request).put(request.match_info["project"], await body(request)))


async def get_lab(request):
    return web.json_response(await labs_of(request).status(request.match_info["project"]))


async def up(request):
    return web.json_response(await labs_of(request).up(request.match_info["project"]))


async def start(request):
    return web.json_response(await labs_of(request).up(request.match_info["project"], recreate=False))


async def stop(request):
    return web.json_response(await labs_of(request).stop(request.match_info["project"]))


async def delete_lab(request):
    return web.json_response(await labs_of(request).down(request.match_info["project"]))


async def logs(request):
    try:
        tail = int(request.query.get("tail", "1000"))
    except ValueError:
        raise BadRequest("tail must be a number")
    text = await labs_of(request).logs(request.match_info["project"], request.query.get("service"), tail)
    return web.json_response({"logs": text})


async def restart(request):
    data = await body(request) if request.can_read_body else {}
    services = data.get("services") or []
    if not isinstance(services, list):
        raise BadRequest("services must be a list")
    return web.json_response(await labs_of(request).restart(request.match_info["project"], services))


async def compose_files(request):
    return web.json_response(labs_of(request).compose_files(request.match_info["project"]))


async def put_files(request):
    data = await body(request)
    return web.json_response(await labs_of(request).write_files(
        request.match_info["project"], data.get("files") or [], data.get("restart") or []))


async def check(request):
    return web.json_response(await request.app[CHECKS].run(request.match_info["project"], await body(request)))


async def accounts(request):
    return web.json_response(await request.app[ACCOUNTS].run(request.match_info["project"], await body(request)))


async def sessions(request):
    return web.json_response(await request.app[SESSIONS].count(request.match_info["project"]))


async def lab_stats(request):
    labs = labs_of(request)
    project = request.match_info["project"]
    labs.require_project(project)
    found = await usage.containers(request.app[CONFIG], usage.project_filters(project))
    if not found and labs.meta(project) is None:
        raise NotFound(f"No lab copy {project} on this host")
    return web.json_response({"project": project, "containers": found})


async def exec_ws(request):
    labs = labs_of(request)
    labs.require_project(request.match_info["project"])
    if labs.meta(request.match_info["project"]) is None:
        raise NotFound(f"No lab copy {request.match_info['project']} on this host")
    return await terminal.handle(request, labs)


def create_app(config, token, fingerprint=""):
    app = web.Application(middlewares=[errors, auth.middleware(token)],
                          client_max_size=config.max_json_mb * 1024 * 1024)
    app[CONFIG] = config
    app[LABS] = Labs(config)
    app[FINGERPRINT] = fingerprint
    app[CHECKS] = Checks(app[LABS])
    app[ACCOUNTS] = Accounts(app[LABS])
    app[SESSIONS] = Sessions(app[LABS])
    lab = "/v1/labs/{project}"
    app.add_routes([
        web.get("/healthz", healthz),
        web.get("/v1/health", health),
        web.get("/v1/stats", stats),
        web.get("/v1/stats/containers", container_stats),
        web.get("/v1/images", list_images),
        web.post("/v1/images/check", check_images),
        web.post("/v1/images/load", load_images),
        web.post("/v1/images/build", build_image),
        web.delete("/v1/images", remove_image),
        web.post("/v1/compose/validate", validate),
        web.get("/v1/labs", list_labs),
        web.put(lab, put_lab),
        web.get(lab, get_lab),
        web.delete(lab, delete_lab),
        web.post(lab + "/up", up),
        web.post(lab + "/start", start),
        web.post(lab + "/stop", stop),
        web.post(lab + "/restart", restart),
        web.get(lab + "/logs", logs),
        web.put(lab + "/files", put_files),
        web.get(lab + "/compose", compose_files),
        web.post(lab + "/check", check),
        web.post(lab + "/accounts", accounts),
        web.get(lab + "/sessions", sessions),
        web.get(lab + "/stats", lab_stats),
        web.get(lab + "/exec", exec_ws),
    ])
    return app

