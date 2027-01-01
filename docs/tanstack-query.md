# Using Kvittering with TanStack Query

On the frontend, the golden rule of `Idempotency-Key` is:

- Generate **one key per user intent** (clicking Submit).
- **Reuse that exact key** if TanStack Query automatically retries the failed/timed-out request (or if the
  network drops right after the server commits).
- Generate a **fresh key** for the next distinct submission.

Because the helper is ~60 lines with zero runtime dependencies, drop
[`examples/quickstart/frontend/idempotentMutation.ts`](../examples/quickstart/frontend/idempotentMutation.ts)
straight into your app:

```ts
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { idempotentMutation } from "./idempotentMutation";

export function useCreateOrder() {
  const queryClient = useQueryClient();

  return useMutation(
    idempotentMutation({
      mutationFn: async (body: { item: string; amountOre: number }, key: string) => {
        const res = await fetch("/api/orders", {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "Idempotency-Key": key,
          },
          body: JSON.stringify(body),
        });
        if (!res.ok) {
          throw new Error(`HTTP ${res.status}`);
        }
        return res.json();
      },
      // Reuses the exact same Idempotency-Key across all 3 retries;
      // rotates automatically when the user submits again.
      retry: 3,
      onSuccess: () => {
        queryClient.invalidateQueries({ queryKey: ["orders"] });
      },
    }),
  );
}
```

### Handling `409 Conflict` vs `OnConcurrent.WAIT`

- If your Spring endpoint uses `@Idempotent(onConcurrent = OnConcurrent.WAIT)` (recommended for interactive UI
  forms), a double-click or race with a retry simply waits briefly and receives the replayed `201`/`200`
  response transparently.
- If your endpoint uses `OnConcurrent.CONFLICT`, it returns `409 Conflict` with a `Retry-After` header; you
  can retry on `409` or network errors (and skip retry on `400`/`422`).
