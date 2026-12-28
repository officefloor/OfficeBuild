# The release pipeline's build image for one version of the platform, tagged with it.
# Fixed versions, as OfficeAssistant's image has. Maven's repository and pnpm's store
# are filled by building the template's application once, so a deploy fetches only
# what an application adds beyond the platform.
# See The operations stack in docs/design.md.
FROM debian:bookworm-slim

RUN apt-get update \
 && apt-get install --yes --no-install-recommends ca-certificates curl git openjdk-17-jdk-headless xz-utils \
 && rm -rf /var/lib/apt/lists/*

ARG MAVEN_VERSION=3.9.16
ARG MAVEN_SHA512=831a8591fe20c8243b1dbe7d71e3244f31d1665b0804b2e825e38cbbe5ce0cafb8338851f90780735568773e0a6cd07bbec107cda0b896b008b861075358b6f6
RUN curl --fail --silent --show-error --location --retry 5 \
      "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/${MAVEN_VERSION}/apache-maven-${MAVEN_VERSION}-bin.tar.gz" \
      --output /tmp/maven.tar.gz \
 && echo "${MAVEN_SHA512}  /tmp/maven.tar.gz" | sha512sum --check \
 && mkdir -p /opt/maven \
 && tar --extract --gzip --file /tmp/maven.tar.gz --strip-components=1 --directory /opt/maven \
 && rm /tmp/maven.tar.gz \
 && ln -s /opt/maven/bin/mvn /usr/local/bin/mvn

ARG NODE_VERSION=22.22.1
ARG NODE_SHA256_AMD64=9a6bc82f9b491279147219f6a18add1e18424dce90d41d2a5fcd69d4924ba3aa
ARG NODE_SHA256_ARM64=0f3550d58d45e5d3cf7103d9e3f69937f09fe82fb5dd474c66a5d816fa58c9ee
ARG PNPM_VERSION=12.26.0
ARG TARGETARCH
RUN case "${TARGETARCH:-amd64}" in \
      amd64) arch=x64; sha256="${NODE_SHA256_AMD64}" ;; \
      arm64) arch=arm64; sha256="${NODE_SHA256_ARM64}" ;; \
      *) echo "No Node for ${TARGETARCH}" >&2; exit 1 ;; \
    esac \
 && curl --fail --silent --show-error --location --retry 5 \
      "https://nodejs.org/dist/v${NODE_VERSION}/node-v${NODE_VERSION}-linux-${arch}.tar.xz" \
      --output /tmp/node.tar.xz \
 && echo "${sha256}  /tmp/node.tar.xz" | sha256sum --check \
 && tar --extract --xz --file /tmp/node.tar.xz --strip-components=1 --directory /usr/local \
      --exclude CHANGELOG.md --exclude README.md --exclude LICENSE --exclude 'share/doc' \
 && rm /tmp/node.tar.xz \
 && npm install --global "pnpm@${PNPM_VERSION}" \
 && npm cache clean --force

# The platform built on this computer, for a SNAPSHOT. Empty for a released version
COPY m2/ /root/.m2/repository/

# Fills Maven's repository and pnpm's store by building the template's application once.
# The deploy is run only to fetch its plugin's own dependencies, so fails without AWS
COPY app/ /tmp/app/
ARG LOCAL_REGISTRY=
# The version of the platform, as the template names the one it was last tested with
ARG OFFICEBUILD_VERSION
RUN cd /tmp/app \
 && mkdir -p /root/.config/pnpm \
 && if [ -n "${LOCAL_REGISTRY}" ]; then \
      printf 'registries:\n  "@officefloor": %s\nminimumReleaseAgeExclude:\n  - "@officefloor/*"\n' "${LOCAL_REGISTRY}" > /root/.config/pnpm/config.yaml; \
    fi \
 && mvn -B "-Dofficebuild-version=${OFFICEBUILD_VERSION}" install -DskipTests \
 && (mvn -B "-Dofficebuild-version=${OFFICEBUILD_VERSION}" -pl app net.officefloor.build:officebuild-maven-plugin:deploy > /tmp/resolve.log 2>&1 || true) \
 && tail -5 /tmp/resolve.log \
 && rm -f /root/.config/pnpm/config.yaml \
 && cd / && rm -rf /tmp/app /tmp/resolve.log

# The store the image filled, used wherever the source is, preferred over fetching.
# The lock file was checked for release age where it was made, and checking again needs the registry
ENV pnpm_config_store_dir=/root/.local/share/pnpm/store \
    pnpm_config_prefer_offline=true \
    pnpm_config_minimum_release_age=0
