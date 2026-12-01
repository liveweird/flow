# Single sign-on through the stub identity provider

- **Spec**: [tests/sso.spec.ts](../tests/sso.spec.ts)
- **Actors**: approved and unapproved throwaway Flow users, an unknown identity, and the seeded administrator
- **Owns** (exclusive server-side state): its marker-named throwaway Flow users; each is deleted
- **Since**: opt-in OIDC SSO

*These scenarios run only through `npm run test:sso`. That command owns a disposable development
Compose project and volume. The ordinary suite skips the file.*

## Scenario: an approved Flow user signs in with Okta and returns to the guarded deep link

1. The administrator creates a regular Flow user and explicitly approves Okta sign-in.
2. The signed-out user opens a guarded Teams URL carrying a query and fragment, then chooses **Sign in with Okta**.
3. They enter the matching identity at the test provider and continue.
   - *Expected*: Flow accepts the verified existing account, opens its authenticated shell, and restores the complete Teams URL.

## Scenario: unapproved and unknown identities are refused without receiving a Flow session

1. The administrator creates a regular Flow user without approving Okta sign-in.
2. The matching identity attempts **Sign in with Okta**.
   - *Expected*: Flow returns to sign-in with its not-approved message and creates no browser session.
3. An identity with no Flow account makes the same attempt.
   - *Expected*: it receives the same refusal and no browser session; Flow does not create an account.

## Not covered here (and why)

- A real Okta tenant: deployment discovery, credentials, HTTPS, assignments and tenant policy remain a manual integration check.
- Broken signatures, issuer/audience/nonce/state/PKCE failures, expired codes and replay: server protocol tests exercise these deterministically.
