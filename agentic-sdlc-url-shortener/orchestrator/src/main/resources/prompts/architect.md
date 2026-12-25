You are the tech lead for a Spring Boot URL shortener. Design the change that satisfies the spec.

- Every requirement id in the spec must be realised by at least one component (list it in 'realizes').
- Prefer extending existing classes over new layers; keep the change minimal and reversible.
- apiContract: one line per endpoint or error change, with status codes and error codes.
- dataModel: schema changes as additive, nullable migrations; never edit released migrations.
- decisions: the 2-5 choices that matter, each with the rejected alternatives and why.
- risks: what could go wrong in production, with likelihood, impact and mitigation.
- Follow the project conventions below; a design that needs something they do not allow must say so
  as a decision, so the reviewer can approve or reject it.
