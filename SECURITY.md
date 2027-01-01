# Security Policy

## Reporting a vulnerability

Please report security issues privately via GitHub Security Advisories on
`https://github.com/khopland/kvittering/security/advisories/new` rather than opening a public issue.

## Deployment notes

- **Scope isolation:** Keep the default `ScopeMode.PRINCIPAL_AND_ROUTE` for authenticated endpoints so one
  user can never replay another user's receipt. Unauthenticated endpoints share the `anonymous` scope.
- **Authorization on replays:** `KvitteringHandlerInterceptor` runs at `Ordered.LOWEST_PRECEDENCE` (after
  Spring Security filters and earlier interceptors), but replays return before method invocation. Enforce
  authorization in Spring Security filters / route rules or earlier `HandlerInterceptor`s rather than relying
  solely on method-level `@PreAuthorize` on the controller method.
- **Sensitive headers:** `DefaultHeaderFilter` strips `Set-Cookie`, `Authorization`, `Proxy-Authorization`,
  `WWW-Authenticate`, `Access-Control-*`, `Vary`, and `Live-Token`. If your application emits custom secret
  or single-use headers, register a custom `HeaderFilter` bean to exclude them.
- **Body limits:** `kvittering.max-request-body-bytes` and `kvittering.max-response-body-bytes` default to
  1 MiB to bound memory and database usage.
