// Only the Workers runtime entrypoint superclass and constant-time comparison
// are shimmed for Node. OAuth handlers, tokens and consent use the real package.
import { registerHooks } from "node:module";
import { timingSafeEqual } from "node:crypto";
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (specifier === "cloudflare:workers") {
      return { url: "data:text/javascript,export class WorkerEntrypoint {}", shortCircuit: true };
    }
    return nextResolve(specifier, context);
  },
});
crypto.subtle.timingSafeEqual ??= (a, b) => timingSafeEqual(Buffer.from(a), Buffer.from(b));
