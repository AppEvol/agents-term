# Multi-distro Linux VM E2E targets for testing the static Rust daemon across
# popular Linux VM environments without involving the Android app.
#
# Available targets (`docker build --target <name>`):
#   vm-ubuntu-2404     Ubuntu 24.04 LTS (dash, curl, cron, zero git/python3)
#   vm-ubuntu-2204     Ubuntu 22.04 LTS (dash, curl, cron, zero git/python3)
#   vm-debian-12       Debian 12 Bookworm (dash, wget-only/no curl, cron, zero git/python3)
#   vm-almalinux-9     AlmaLinux 9 / RHEL 9 compatible (bash, curl, cronie, zero git)
#   vm-fedora-41       Fedora 41 (bash, curl, no cron -> detached-only fallback, zero git)
#   vm-amazonlinux-2023 Amazon Linux 2023 / AWS EC2 (bash, curl, no cron, zero git)
#   vm-alpine-321      Alpine Linux 3.21 (musl libc, BusyBox ash, wget-only/no curl, zero git/python3)
#
# Ubuntu 24.04, Debian 12, Fedora 41 and Alpine also carry TigerVNC's `Xvnc` for the virtual
# desktop tests, and `xev` to see the input a viewer sends arrive on the display. The other
# targets do without them, as a VM does until someone installs TigerVNC.

# ---------------------------------------------------------------------------
# 1. Ubuntu 24.04 LTS (zero git, zero python3, curl + dash + Vixie cron)
# ---------------------------------------------------------------------------
FROM mirror.gcr.io/library/ubuntu:24.04@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391 AS vm-ubuntu-2404

ENV DEBIAN_FRONTEND=noninteractive

RUN apt-get -o Acquire::Retries=3 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 update \
    && apt-get -o Acquire::Retries=3 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 install -y --no-install-recommends \
    bash \
    busybox-static \
    ca-certificates \
    cron \
    curl \
    openssh-server \
    procps \
    socat \
    tigervnc-standalone-server \
    x11-utils \
    && rm -rf /var/lib/apt/lists/* \
    && ! command -v git \
    && ! command -v python3

RUN useradd -m -s /bin/bash vmuser \
    && echo "vmuser:agentsterm-e2e-pass" | chpasswd \
    && mkdir -p /run/sshd /home/vmuser/.ssh /home/vmuser/projects \
    && chown -R vmuser:vmuser /home/vmuser \
    && chmod 700 /home/vmuser/.ssh

RUN mkdir -p /etc/ssh/sshd_config.d \
    && printf '%s\n' \
      'PasswordAuthentication yes' \
      'PubkeyAuthentication yes' \
      'PermitRootLogin no' \
      'UsePAM yes' \
      'AllowTcpForwarding yes' \
      'ClientAliveInterval 30' \
      > /etc/ssh/sshd_config.d/99-agentsterm-e2e.conf

COPY fake-bin/tailscale /usr/local/bin/tailscale
COPY fake-bin/agy /usr/local/bin/agy
COPY fake-bin/claude /usr/local/bin/claude
COPY fake-bin/codex /usr/local/bin/codex
COPY vm-entrypoint.sh /usr/local/bin/vm-entrypoint.sh

RUN chmod 755 \
    /usr/local/bin/tailscale \
    /usr/local/bin/agy \
    /usr/local/bin/claude \
    /usr/local/bin/codex \
    /usr/local/bin/vm-entrypoint.sh

EXPOSE 22 17591
ENTRYPOINT ["/usr/local/bin/vm-entrypoint.sh"]

# ---------------------------------------------------------------------------
# 2. Ubuntu 22.04 LTS (zero git, zero python3, curl + dash + Vixie cron)
# ---------------------------------------------------------------------------
FROM mirror.gcr.io/library/ubuntu:22.04@sha256:b000e69a50ff940390233025e7a337fb8469b509e2334fa4d018ac30f3e18cdb AS vm-ubuntu-2204

ENV DEBIAN_FRONTEND=noninteractive

RUN apt-get -o Acquire::Retries=3 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 update \
    && apt-get -o Acquire::Retries=3 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 install -y --no-install-recommends \
    bash \
    busybox-static \
    ca-certificates \
    cron \
    curl \
    openssh-server \
    procps \
    socat \
    && rm -rf /var/lib/apt/lists/* \
    && ! command -v git \
    && ! command -v python3

RUN useradd -m -s /bin/bash vmuser \
    && echo "vmuser:agentsterm-e2e-pass" | chpasswd \
    && mkdir -p /run/sshd /home/vmuser/.ssh /home/vmuser/projects \
    && chown -R vmuser:vmuser /home/vmuser \
    && chmod 700 /home/vmuser/.ssh

RUN mkdir -p /etc/ssh/sshd_config.d \
    && printf '%s\n' \
      'PasswordAuthentication yes' \
      'PubkeyAuthentication yes' \
      'PermitRootLogin no' \
      'UsePAM yes' \
      'AllowTcpForwarding yes' \
      'ClientAliveInterval 30' \
      > /etc/ssh/sshd_config.d/99-agentsterm-e2e.conf

COPY fake-bin/tailscale /usr/local/bin/tailscale
COPY fake-bin/agy /usr/local/bin/agy
COPY fake-bin/claude /usr/local/bin/claude
COPY fake-bin/codex /usr/local/bin/codex
COPY vm-entrypoint.sh /usr/local/bin/vm-entrypoint.sh

RUN chmod 755 \
    /usr/local/bin/tailscale \
    /usr/local/bin/agy \
    /usr/local/bin/claude \
    /usr/local/bin/codex \
    /usr/local/bin/vm-entrypoint.sh

EXPOSE 22 17591
ENTRYPOINT ["/usr/local/bin/vm-entrypoint.sh"]

# ---------------------------------------------------------------------------
# 3. Debian 12 Bookworm (zero git, zero python3, wget-only / NO curl + cron)
# ---------------------------------------------------------------------------
FROM mirror.gcr.io/library/debian:12-slim@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e AS vm-debian-12

ENV DEBIAN_FRONTEND=noninteractive

RUN apt-get -o Acquire::Retries=3 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 update \
    && apt-get -o Acquire::Retries=3 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 install -y --no-install-recommends \
    bash \
    busybox-static \
    ca-certificates \
    cron \
    openssh-server \
    procps \
    socat \
    tigervnc-standalone-server \
    wget \
    x11-utils \
    && rm -rf /var/lib/apt/lists/* \
    && ! command -v git \
    && ! command -v python3 \
    && ! command -v curl

RUN useradd -m -s /bin/bash vmuser \
    && echo "vmuser:agentsterm-e2e-pass" | chpasswd \
    && mkdir -p /run/sshd /home/vmuser/.ssh /home/vmuser/projects \
    && chown -R vmuser:vmuser /home/vmuser \
    && chmod 700 /home/vmuser/.ssh

RUN mkdir -p /etc/ssh/sshd_config.d \
    && printf '%s\n' \
      'PasswordAuthentication yes' \
      'PubkeyAuthentication yes' \
      'PermitRootLogin no' \
      'UsePAM yes' \
      'AllowTcpForwarding yes' \
      'ClientAliveInterval 30' \
      > /etc/ssh/sshd_config.d/99-agentsterm-e2e.conf

COPY fake-bin/tailscale /usr/local/bin/tailscale
COPY fake-bin/agy /usr/local/bin/agy
COPY fake-bin/claude /usr/local/bin/claude
COPY fake-bin/codex /usr/local/bin/codex
COPY vm-entrypoint.sh /usr/local/bin/vm-entrypoint.sh

RUN chmod 755 \
    /usr/local/bin/tailscale \
    /usr/local/bin/agy \
    /usr/local/bin/claude \
    /usr/local/bin/codex \
    /usr/local/bin/vm-entrypoint.sh

EXPOSE 22 17591
ENTRYPOINT ["/usr/local/bin/vm-entrypoint.sh"]

# ---------------------------------------------------------------------------
# 4. AlmaLinux 9 / RHEL 9 compatible (bash, curl, cronie, zero git)
# ---------------------------------------------------------------------------
FROM mirror.gcr.io/library/almalinux:9@sha256:02df05719ef287ebd0df0a1eedb9172a00bd70703aed7b25660e426b8e0d6047 AS vm-almalinux-9

RUN dnf install -y --setopt=install_weak_deps=False --setopt=retries=5 --setopt=timeout=30 \
    cronie \
    openssh-server \
    procps-ng \
    shadow-utils \
    socat \
    && dnf clean all \
    && ! command -v git

RUN useradd -m -s /bin/bash vmuser \
    && echo "vmuser:agentsterm-e2e-pass" | chpasswd \
    && mkdir -p /run/sshd /home/vmuser/.ssh /home/vmuser/projects \
    && chown -R vmuser:vmuser /home/vmuser \
    && chmod 700 /home/vmuser/.ssh

RUN mkdir -p /etc/ssh/sshd_config.d \
    && printf '%s\n' \
      'PasswordAuthentication yes' \
      'PubkeyAuthentication yes' \
      'PermitRootLogin no' \
      'UsePAM no' \
      'AllowTcpForwarding yes' \
      'ClientAliveInterval 30' \
      > /etc/ssh/sshd_config.d/99-agentsterm-e2e.conf

COPY fake-bin/tailscale /usr/local/bin/tailscale
COPY fake-bin/agy /usr/local/bin/agy
COPY fake-bin/claude /usr/local/bin/claude
COPY fake-bin/codex /usr/local/bin/codex
COPY vm-entrypoint.sh /usr/local/bin/vm-entrypoint.sh

RUN chmod 755 \
    /usr/local/bin/tailscale \
    /usr/local/bin/agy \
    /usr/local/bin/claude \
    /usr/local/bin/codex \
    /usr/local/bin/vm-entrypoint.sh

EXPOSE 22 17591
ENTRYPOINT ["/usr/local/bin/vm-entrypoint.sh"]

# ---------------------------------------------------------------------------
# 5. Fedora 41 (bash, curl, NO cron -> detached-only fallback, zero git/python3)
# ---------------------------------------------------------------------------
FROM mirror.gcr.io/library/fedora:41@sha256:f1a3fab47bcb3c3ddf3135d5ee7ba8b7b25f2e809a47440936212a3a50957f3d AS vm-fedora-41

RUN dnf install -y --setopt=install_weak_deps=False --setopt=retries=5 --setopt=timeout=30 \
    busybox \
    openssh-server \
    passwd \
    procps-ng \
    shadow-utils \
    socat \
    tigervnc-server-minimal \
    xev \
    && dnf clean all \
    && ! command -v git \
    && ! command -v python3 \
    && ! command -v crontab

RUN useradd -m -s /bin/bash vmuser \
    && echo "vmuser:agentsterm-e2e-pass" | chpasswd \
    && mkdir -p /run/sshd /home/vmuser/.ssh /home/vmuser/projects \
    && chown -R vmuser:vmuser /home/vmuser \
    && chmod 700 /home/vmuser/.ssh

RUN mkdir -p /etc/ssh/sshd_config.d \
    && printf '%s\n' \
      'PasswordAuthentication yes' \
      'PubkeyAuthentication yes' \
      'PermitRootLogin no' \
      'UsePAM no' \
      'AllowTcpForwarding yes' \
      'ClientAliveInterval 30' \
      > /etc/ssh/sshd_config.d/99-agentsterm-e2e.conf

COPY fake-bin/tailscale /usr/local/bin/tailscale
COPY fake-bin/agy /usr/local/bin/agy
COPY fake-bin/claude /usr/local/bin/claude
COPY fake-bin/codex /usr/local/bin/codex
COPY vm-entrypoint.sh /usr/local/bin/vm-entrypoint.sh

RUN chmod 755 \
    /usr/local/bin/tailscale \
    /usr/local/bin/agy \
    /usr/local/bin/claude \
    /usr/local/bin/codex \
    /usr/local/bin/vm-entrypoint.sh

EXPOSE 22 17591
ENTRYPOINT ["/usr/local/bin/vm-entrypoint.sh"]

# ---------------------------------------------------------------------------
# 6. Amazon Linux 2023 / AWS EC2 default (bash, curl, NO cron, zero git)
# ---------------------------------------------------------------------------
FROM mirror.gcr.io/library/amazonlinux:2023@sha256:0b8460a39462f1efd41152593a6aa68e48b6a203fe45784196656c0792bba11f AS vm-amazonlinux-2023

RUN dnf install -y --setopt=install_weak_deps=False --setopt=retries=5 --setopt=timeout=30 \
    openssh-server \
    procps-ng \
    shadow-utils \
    socat \
    && dnf clean all \
    && ! command -v git \
    && ! command -v crontab

RUN useradd -m -s /bin/bash vmuser \
    && echo "vmuser:agentsterm-e2e-pass" | chpasswd \
    && mkdir -p /run/sshd /home/vmuser/.ssh /home/vmuser/projects \
    && chown -R vmuser:vmuser /home/vmuser \
    && chmod 700 /home/vmuser/.ssh

RUN mkdir -p /etc/ssh/sshd_config.d \
    && printf '%s\n' \
      'PasswordAuthentication yes' \
      'PubkeyAuthentication yes' \
      'PermitRootLogin no' \
      'UsePAM no' \
      'AllowTcpForwarding yes' \
      'ClientAliveInterval 30' \
      > /etc/ssh/sshd_config.d/99-agentsterm-e2e.conf

COPY fake-bin/tailscale /usr/local/bin/tailscale
COPY fake-bin/agy /usr/local/bin/agy
COPY fake-bin/claude /usr/local/bin/claude
COPY fake-bin/codex /usr/local/bin/codex
COPY vm-entrypoint.sh /usr/local/bin/vm-entrypoint.sh

RUN chmod 755 \
    /usr/local/bin/tailscale \
    /usr/local/bin/agy \
    /usr/local/bin/claude \
    /usr/local/bin/codex \
    /usr/local/bin/vm-entrypoint.sh

EXPOSE 22 17591
ENTRYPOINT ["/usr/local/bin/vm-entrypoint.sh"]

# ---------------------------------------------------------------------------
# 7. Alpine Linux 3.21 (pure musl, BusyBox ash, wget-only/NO curl, zero git/python3)
# ---------------------------------------------------------------------------
FROM mirror.gcr.io/library/alpine:3.21@sha256:bc21487101ae47172509130ee1092cc273a831968d64b617776d1f69c81e42ab AS vm-alpine-321

RUN attempt=1; \
    while :; do \
      if apk add --no-cache \
        bash \
        busybox-extras \
        ca-certificates \
        openssh \
        procps-ng \
        socat \
        tigervnc \
        xev; then \
        break; \
      fi; \
      if [ "$attempt" -ge 3 ]; then \
        exit 1; \
      fi; \
      attempt=$((attempt + 1)); \
      sleep 3; \
    done \
    && ! command -v git \
    && ! command -v python3 \
    && ! command -v curl

RUN adduser -D -s /bin/bash vmuser \
    && echo "vmuser:agentsterm-e2e-pass" | chpasswd \
    && mkdir -p /run/sshd /home/vmuser/.ssh /home/vmuser/projects \
    && chown -R vmuser:vmuser /home/vmuser \
    && chmod 700 /home/vmuser/.ssh

RUN sed -i 's/^#\?PasswordAuthentication .*/PasswordAuthentication yes/' /etc/ssh/sshd_config \
    && sed -i 's/^#\?PubkeyAuthentication .*/PubkeyAuthentication yes/' /etc/ssh/sshd_config \
    && sed -i 's/^#\?PermitRootLogin .*/PermitRootLogin no/' /etc/ssh/sshd_config \
    && echo "AllowTcpForwarding yes" >> /etc/ssh/sshd_config \
    && echo "ClientAliveInterval 30" >> /etc/ssh/sshd_config

COPY fake-bin/tailscale /usr/local/bin/tailscale
COPY fake-bin/agy /usr/local/bin/agy
COPY fake-bin/claude /usr/local/bin/claude
COPY fake-bin/codex /usr/local/bin/codex
COPY vm-entrypoint.sh /usr/local/bin/vm-entrypoint.sh

RUN chmod 755 \
    /usr/local/bin/tailscale \
    /usr/local/bin/agy \
    /usr/local/bin/claude \
    /usr/local/bin/codex \
    /usr/local/bin/vm-entrypoint.sh

EXPOSE 22 17591
ENTRYPOINT ["/usr/local/bin/vm-entrypoint.sh"]
