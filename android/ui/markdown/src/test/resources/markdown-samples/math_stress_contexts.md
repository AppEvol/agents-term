## 6. In a table and quote

| Name | Formula |
|---|---|
| Circle area | $A = \pi r^2$ |
| Normal PDF | $\frac{1}{\sigma\sqrt{2\pi}} e^{-\frac{(x-\mu)^2}{2\sigma^2}}$ |

> Gauss's law: $\nabla \cdot \mathbf{E} = \frac{\rho}{\varepsilon_0}$

## 7. Alternate delimiters

Parentheses style: \(a^2 + b^2 = c^2\)

Bracket style:

\[
\oint_C \mathbf{B} \cdot d\mathbf{l} = \mu_0 I
\]

Fenced `math` block:

```math
\binom{n}{k} = \frac{n!}{k!(n-k)!}
```

## 8. Should NOT render as math

- Currency: it costs $5 today and $10 tomorrow
- Escaped: \$x^2\$
- Code: `$x^2$`

## 9. Error handling

Invalid LaTeX, which should fail gracefully without breaking the lines after it:

$$
\frac{1}{ \undefinedcommand{x}
$$

If you can read this sentence normally, error recovery works.
