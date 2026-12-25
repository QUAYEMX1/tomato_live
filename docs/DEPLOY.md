# Deploying Tomato Live

This service is a normal Spring Boot HTTP server that also runs background workers and an
SSE stream. It ships as a Docker image, so it runs anywhere that can host a container.
Two paths are documented:

1. **Vercel** (container runtime) - the one you asked for.
2. **A persistent container host** (Render / Railway / Fly) - the safer option for the
   100-rider dispatch test, because the process never scales to zero.

Use only your **personal** Vercel + GitHub accounts.

---

## 1. Vercel (Container Runtime, beta)

Vercel can build and run a `Dockerfile` as a Function on Fluid compute. The repository has a
root `Dockerfile` and no `package.json`, so Vercel selects the **Container** preset
automatically.

### Steps

1. Push the project to your **personal** GitHub account (public repository):

   ```bash
   cd tomato-live
   git remote add origin https://github.com/<you>/tomato-live.git
   git push -u origin main
   ```

2. Go to <https://vercel.com/new> while signed in with your personal GitHub account, and
   import that repository. (Check the scope selector says your personal username, not a
   company team.)

3. If Vercel asks for a framework, choose **Container**. From the CLI the equivalent is:

   ```bash
   npx vercel@latest project update --framework container --yes
   ```

4. Add these environment variables for **Production** (and Preview if you use it):

   | Variable | Value | Why |
   |---|---|---|
   | `PORT` | `80` | Vercel routes to port 80 by default; the app reads `PORT`. |
   | `EVAL_HOOKS_ENABLED` | `true` | Enables `POST /api/eval/actors` for the grader. |
   | `PAYMENTS_MODE` | `mock` | Checkout is auto-paid, so dispatch tests do not depend on the webhook. Use `webhook` to force signed payments before ACCEPTED. |
   | `WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | Required by the brief; also the default. |
   | `JWT_SECRET` | a random string of **at least 32 characters** | Token signing key. Generate with `openssl rand -hex 32`. |

   Optional, if you want data to survive a cold start, add a Postgres database (Neon from
   the Vercel Marketplace) and set `DB_URL`, `DB_USER`, `DB_PASSWORD`:

   ```
   DB_URL=jdbc:postgresql://<host>/<database>?sslmode=require
   ```

   The tables are created automatically (`DDL_AUTO=update`).

5. Deploy. The first build compiles with Maven and takes a few minutes.

6. Verify:

   ```bash
   curl https://<project>.vercel.app/                       # landing JSON
   curl https://<project>.vercel.app/actuator/health        # {"status":"UP"}
   curl -X POST https://<project>.vercel.app/api/eval/actors \
        -H 'content-type: application/json' \
        -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":12.9716,"lng":77.5946}}'
   ```

   Swagger UI: `https://<project>.vercel.app/docs`

### CLI instead of the dashboard

```bash
cd tomato-live
npx vercel@latest login          # choose GitHub, personal account
npx vercel@latest link           # create/link the project
npx vercel@latest env add PORT production          # 80
npx vercel@latest env add EVAL_HOOKS_ENABLED production   # true
npx vercel@latest env add PAYMENTS_MODE production        # mock
npx vercel@latest env add WEBHOOK_SECRET production       # whsec_aiopen_r2_test
npx vercel@latest env add JWT_SECRET production           # openssl rand -hex 32
npx vercel@latest --prod
```

### Vercel caveats (read before the walkthrough)

* **Scale to zero.** Container Functions with no traffic for 5 minutes are shut down. The
  first request after that is a cold start (tens of seconds) and the in-memory H2 database
  is empty again. Warm the deployment (open `/actuator/health`) right before you demo, and
  create actors in the same session.
* **SSE is bounded by the function duration.** Vercel Functions have a maximum invocation
  time; the tracking stream is closed when it is reached. `EventSource` reconnects and gets
  a fresh `snapshot`, so the customer still sees the rider, but a very long single stream is
  not possible on any serverless platform.
* **Instances do not share memory.** This was the blocker found in testing: under the
  100-rider simulation Vercel ran more than one instance, so actors and restaurants created
  on instance A were missing on instance B and order creation failed with
  `RESTAURANT_NOT_FOUND` (0 orders created). The same happens to rider locations, the
  dispatch queue and SSE subscribers. The database row locks and conditional capacity
  updates still prevent double assignment, but the overall flow needs one process.
  **For the graded 100 riders / 300 orders simulator use a single always-on container**
  (section 2); Vercel is fine for a single-user demo only.
* **Cold starts return 503.** After 5 minutes idle, the first request returned `503` for
  about 20 seconds before the instance was ready. An automated grader calling
  `/api/eval/actors` first would fail unless it retries.
* **Container runtime is beta.** If the build asks for a framework, set it to Container.

---

## 2. Persistent container host (required for the graded simulator)

Any host that runs one container continuously is the correct fit for this architecture -
and testing showed it is **not optional**: on Vercel the simulator could not even create an
order, because the actors created on one serverless instance did not exist on the next.

* **Render**: New -> Web Service -> Docker -> pick the repository.
  Set the same environment variables (`PORT` is injected by Render, do not set it), use a
  paid **Starter** instance so it does not spin down. Health check path:
  `/actuator/health`. A `render.yaml` blueprint is included in the repo; **New -> Blueprint**
  and pick the repo to deploy with one click.
* **Railway**: New Project -> Deploy from repo; it detects the Dockerfile.
* **Fly.io**: `fly launch --dockerfile Dockerfile` and keep one machine running.

On these hosts the process, the dispatch workers and the SSE fan-out stay alive, and the
100-rider / 300-order simulator runs exactly as it does locally (verified: 300/300 orders,
0 double assignments, 0 capacity violations).

---

## 3. What the grader needs

* Public GitHub repository with the code.
* A public base URL where these work:
  * `POST /api/eval/actors`
  * `POST /api/orders`, `POST /api/orders/{id}/status`, `GET /api/orders/{id}`
  * `GET /api/orders/{id}/track` (SSE)
  * `POST /api/payments/webhook` with `X-Signature`
* `EVAL_HOOKS_ENABLED=true` on that deployment.
