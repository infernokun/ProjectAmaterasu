"""Structured API errors: {"error": {"code", "message", "details"}}, as the Docker agent's."""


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

    def body(self):
        return {"error": {"code": self.code, "message": self.message, "details": self.details}}


class BadRequest(AgentError):
    status, code = 400, "bad_request"


class Unauthorized(AgentError):
    status, code = 401, "unauthorized"


class NotFound(AgentError):
    status, code = 404, "not_found"


class Conflict(AgentError):
    status, code = 409, "conflict"


class TooLarge(AgentError):
    status, code = 413, "too_large"


class InvalidDataset(AgentError):
    status, code = 422, "invalid_dataset"


class HelperError(AgentError):
    status, code = 502, "helper_error"
