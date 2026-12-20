```diff
diff --git a/App.kt b/App.kt
--- a/App.kt
+++ b/App.kt
@@ -1,3 +1,4 @@
 fun greet(name: String): String {
-    return "hi $name"
+    val label = name.trim()
+    return "hello $label"
 }
```

```python
@lru_cache(maxsize=32)
def fib(n: int) -> int:
    # Base case
    return n if n < 2 else fib(n - 1) + fib(n - 2)
```

```typescript
export interface Result { ok: boolean; count: number; }
// Compute summary
export const msg = `total=${42}`;
```

```rust
pub fn parse(input: &str) -> Result<usize, &str> {
    Ok(input.len()) // bytes
}
```

```json
{"ready": true, "retries": 3, "error": null}
```

```bash
# Deploy script
export TARGET="$HOME/app"
```

```sql
SELECT id, name FROM users WHERE active = 1 -- live
```

```markdown
# Heading
- Bullet with `inline`
```
