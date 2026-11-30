import { defineRailway, project, service } from "railway/iac";
// This repository manages only its own resources in the environment. Other
// repositories export their own partial name.
// See https://docs.railway.com/infrastructure-as-code#multi-repo-projects
export const partial = "api";
// Restart policy Always (railway/iac 3.19 supports deploy.restartPolicyType): a crash loop must never
// leave the service down for good. Every `railway up` applies this file, so a setting made only in the
// dashboard is reset to ON_FAILURE on the next deploy (seen on 30 Nov 2026).
export default defineRailway(() => {
  const api = service("api", {
    build: { buildEnvironment: "V3", builder: "DOCKERFILE", dockerfilePath: "Dockerfile" },
    healthcheck: "/actuator/health/readiness",
    healthcheckTimeout: 300,
    deploy: { restartPolicyType: "ALWAYS" },
    replicas: { "iad": 1 },
  });

  return project("pharmacy-core-test", {
    variables: { managed: false },
    resources: [api],
  });
});
