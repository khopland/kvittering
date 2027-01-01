import type { UseMutationOptions } from "@tanstack/react-query";

export interface IdempotentMutationOptions<TData, TError, TVariables, TContext>
  extends Omit<UseMutationOptions<TData, TError, TVariables, TContext>, "mutationFn"> {
  /** Receives your variables plus a stable Idempotency-Key reused across automatic retries of the same call. */
  mutationFn: (variables: TVariables, idempotencyKey: string) => Promise<TData>;
  /** Custom key generator. Defaults to crypto.randomUUID(). */
  generateKey?: () => string;
}

/**
 * Wraps TanStack Query's useMutation options so every mutate() call gets one fresh Idempotency-Key
 * that is reused across automatic retries of that same call, then rotated on the next user submission.
 *
 * Example:
 * ```ts
 * const createOrder = useMutation(
 *   idempotentMutation({
 *     mutationFn: (body: CreateOrder, key) =>
 *       fetch("/api/orders", {
 *         method: "POST",
 *         headers: { "Content-Type": "application/json", "Idempotency-Key": key },
 *         body: JSON.stringify(body),
 *       }).then((r) => {
 *         if (!r.ok) throw new Error(`HTTP ${r.status}`);
 *         return r.json();
 *       }),
 *     retry: 3,
 *   })
 * );
 * ```
 */
export function idempotentMutation<
  TData = unknown,
  TError = Error,
  TVariables = void,
  TContext = unknown,
>(
  options: IdempotentMutationOptions<TData, TError, TVariables, TContext>,
): UseMutationOptions<TData, TError, TVariables, TContext> {
  const { mutationFn, generateKey = () => crypto.randomUUID(), onMutate, onSettled, ...rest } = options;

  // One key per logical mutate() invocation; reused if TanStack Query retries the same invocation.
  const keys = new WeakMap<object, string>();
  let currentKey: string | null = null;

  return {
    ...rest,
    onMutate: async (variables, context) => {
      const key = generateKey();
      currentKey = key;
      if (variables !== null && typeof variables === "object") {
        keys.set(variables as object, key);
      }
      return onMutate ? await onMutate(variables, context) : (undefined as TContext);
    },
    mutationFn: (variables) => {
      const key =
        (variables !== null && typeof variables === "object" ? keys.get(variables as object) : undefined) ??
        currentKey ??
        generateKey();
      currentKey = key;
      return mutationFn(variables, key);
    },
    onSettled: (data, error, variables, onMutateResult, context) => {
      if (variables !== null && typeof variables === "object") {
        keys.delete(variables as object);
      }
      currentKey = null;
      return onSettled?.(data, error, variables, onMutateResult, context);
    },
  };
}
