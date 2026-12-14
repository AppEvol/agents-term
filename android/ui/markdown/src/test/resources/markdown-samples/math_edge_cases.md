## Math Edge Cases & Contexts

Currency like $15,995 and $3,000, shell variables like $HOME and ${USER}, and inline code `$\alpha^2$` stay literal alongside $\alpha + \beta \ne 0$.

- Display formula inside a bullet list:

  $$
  \int_{0}^{1} x^2\,dx = \frac{1}{3}
  $$

> Display formula inside a blockquote:
>
> $$
> \text{Target Loss} = (\text{Realized Gains}) - \$15,995 + \$3,000
> $$

### Wide Scrollable Formula

$$
S_n = a_0 + \frac{a_1}{1 + x} + \frac{a_2}{(1 + x)^2} + \frac{a_3}{(1 + x)^3} + \cdots + \frac{a_n}{(1 + x)^n} = \sum_{k=0}^{n} \frac{a_k}{(1 + x)^k}
$$

### Graceful Fallback

Unsupported commands stay verbatim: $\unknowncmd{x}$ and:

$$
\unknowncmd{a + b}
$$
