# API reference (v0.4.4)

_Generated from the controller source by the documentation agent. Do not edit by hand._

| Method | Path | Handler | Description |
|---|---|---|---|
| GET | `/{code}/analytics` | `` |  |
| POST | `` | `` | Operator guidance on issuing a key for browser sign-in, published with the create operation. |
| POST | `/{id}/set-password-link` | `` |  |
| DELETE | `/{id}` | `` |  |
| GET | `/` | `HomeController.home` |  |
| GET | `/app` | `HomeController.app` |  |
| GET | `/app/` | `HomeController.homepage` |  |
| POST | `` | `` |  |
| GET | `/{code}` | `` |  |
| DELETE | `/{code}` | `` |  |

## Errors

All errors use one envelope: `{"error": {"code": "...", "message": "..."}}`.

| HTTP status | Error code |
|---|---|
| BAD_REQUEST | `ALIAS_RESERVED` |
| CONFLICT | `ALIAS_TAKEN` |
| CONFLICT | `EMAIL_ALREADY_REGISTERED` |
| FORBIDDEN | `FORBIDDEN` |
| NOT_FOUND | `KEY_NOT_FOUND` |
| GONE | `LINK_EXPIRED` |
| NOT_FOUND | `LINK_NOT_FOUND` |
| CONFLICT | `PASSWORD_ALREADY_SET` |
| TOO_MANY_REQUESTS | `RATE_LIMITED` |
