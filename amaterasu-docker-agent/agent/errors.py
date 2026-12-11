"""Structured API errors: {"error": {"code", "message", "details"}}."""

from aiohttp import web


class AgentError(Exception):
    status = 500
    code = "internal_error"

    def __init__(self, message, details=None, status=None, code=None):
        super().__init__(message)
        self.message = message
        self.details = list(details or [])
        if status is not None:
            self.status = status
        if code is not None:
            self.code = code

    def response(self):
        return web.json_response(
            {"error": {"code": self.code, "message": self.message, "details": self.details}},
            status=self.status,
        )


class BadRequest(AgentError):
    status, code = 400, "bad_request"


class Unauthorized(AgentError):
    status, code = 401, "unauthorized"


class NotFound(AgentError):
    status, code = 404, "not_found"


class Conflict(AgentError):
    status, code = 409, "conflict"


class ImagesMissing(AgentError):
    status, code = 409, "images_missing"


class DiskLow(AgentError):
    status, code = 507, "disk_low"


class SubnetInUse(AgentError):
    status, code = 409, "subnet_in_use"


class TooLarge(AgentError):
    status, code = 413, "too_large"


class PolicyViolation(AgentError):
    status, code = 422, "policy_violation"


class InvalidCompose(AgentError):
    status, code = 422, "invalid_compose"


class DockerError(AgentError):
    status, code = 502, "docker_error"


class DockerUnavailable(AgentError):
    status, code = 503, "docker_unavailable"


class Timeout(AgentError):
    status, code = 504, "timeout"
