## TeX Compatibility & Inline Fixes

Inline limit $\lim_{n \to \infty} \left(1 + \frac{1}{n}\right)^n = e$, sets $(0, 1)^n$ and $(\Omega, \mathcal{F}, \mathbb{P})$, expectation $\mu = \mathbb{E}[X_i]$, determinant $\det(AB) = \det(A)\det(B)$, fractions $\frac{\rho}{\varepsilon_0}$, $\frac{1}{n}$, and $\frac{1 + \sqrt{5}}{2}$, bold $\nabla \cdot \mathbf{E} = \frac{\rho}{\varepsilon_0}$, convergence $\sqrt{n}(\bar{X}_n - \mu) \xrightarrow{d} \mathcal{N}(0, \sigma^2)$, and Euler $e^{i\pi} + 1 = 0$.

### Closing Sized Delimiters

$$
A(m, n) = \begin{cases} A\big(m - 1, A(m, n - 1)\big) & \text{if } m, n > 0 \\ \big[m\big] + \big\{n\big\} + \big\langle 1 \big\rangle & \text{if } m = 0 \\ \big\lfloor n \big\rfloor + \big\lceil n \big\rceil & \text{otherwise} \end{cases}
$$

### GELU, Continued Fraction & Binomial

$$
\operatorname{GELU}(x) \approx \frac{x}{2}\left(1 + \tanh\!\left[\sqrt{\frac{2}{\pi}}\left(x + 0.044715\, x^3\right)\right]\right)
$$

$$
\pi = 3 + \cfrac{1^2}{6 + \cfrac{3^2}{6 + \ddots}}, \qquad \binom{n}{k} = \frac{n!}{k!(n - k)!}
$$

### Extensible Arrows, Expectation & KL Spacing

$$
\sqrt{n}(\bar{X}_n - \mu) \xrightarrow{d} \mathcal{N}(0, \sigma^2), \qquad X \xleftarrow[n \to \infty]{\text{in prob.}} \mathbb{E}[X]
$$

$$
D_{\mathrm{KL}}(P \parallel Q) = \sum_{x \in \mathcal{X}} P(x)\log \frac{P(x)}{Q(x)}
$$