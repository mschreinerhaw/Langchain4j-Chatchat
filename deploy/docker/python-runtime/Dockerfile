FROM python:3.11-slim

ARG RUNTIME_UID=10001
ARG RUNTIME_GID=10001

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    PIP_NO_CACHE_DIR=1 \
    MPLCONFIGDIR=/tmp/matplotlib \
    TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    MATPLOTLIBRC=/opt/chatchat/matplotlib

# ============================================================
# 系统基础组件
# ============================================================
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates \
        fontconfig \
        fonts-noto-cjk fonts-wqy-microhei \
        curl \
        wget \
        git \
        ripgrep \
        gcc \
        g++ \
        make \
        unixodbc \
        unixodbc-dev \
        libpq-dev \
        libsasl2-dev \
        libsasl2-modules \
        libkrb5-dev \
        krb5-user \
    && rm -rf /var/lib/apt/lists/*

# ============================================================
# 创建 Runtime 非 root 用户
# ============================================================
RUN groupadd --gid "${RUNTIME_GID}" runner \
    && useradd \
        --uid "${RUNTIME_UID}" \
        --gid "${RUNTIME_GID}" \
        --create-home \
        --shell /usr/sbin/nologin \
        runner

# ============================================================
# Python dependencies
# ============================================================
COPY requirements.lock /opt/chatchat/requirements.lock

RUN python -m pip install \
        --no-cache-dir \
        --requirement /opt/chatchat/requirements.lock \
    && python -m pip check

COPY analysis-sdk/src/analysis_sdk/ /usr/local/lib/python3.11/site-packages/analysis_sdk/
RUN MPLBACKEND=Agg POLARS_MAX_THREADS=2 python3 -I -B -m analysis_sdk.doc_index
RUN chmod a+r /usr/local/lib/python3.11/site-packages/analysis_sdk/*.py \
 && python -c "import analysis_sdk; print(analysis_sdk.__version__)"

# Keep fonts/config in the image, never download them inside an execution sandbox.
COPY matplotlibrc /opt/chatchat/matplotlib/matplotlibrc
COPY verify-fonts.py verify-report-runtime.py /opt/chatchat/
COPY configure-fonts.py /opt/chatchat/configure-fonts.py
RUN python /opt/chatchat/configure-fonts.py

# ============================================================
# Runtime directories
# ============================================================
RUN mkdir -p \
        /workspace \
        /data \
        /output \
        /tmp/matplotlib \
    && chown -R runner:runner \
        /workspace \
        /data \
        /output \
        /tmp/matplotlib

WORKDIR /workspace

USER runner:runner

RUN python /opt/chatchat/verify-fonts.py \
    && /usr/local/bin/python3 -I -B /opt/chatchat/verify-report-runtime.py

CMD ["python"]
