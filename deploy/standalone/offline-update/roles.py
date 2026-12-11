"""Supported standalone Runtime OS service names and additive schema updates."""
SERVICES = {
    "api": "api", "worker1": "api", "worker2": "api",
    "mcp": "mcp", "news": "news", "gateway": "gateway",
    "node1": "native", "node2": "native", "recovery1": "native", "recovery2": "native",
    "executor1": "native", "executor2": "native", "studio": "native", "studio-executor": "native",
    "frontend-resource-hub": "frontend", "frontend-worker": "frontend",
}
CORE = {"api", "mcp", "news", "gateway", "frontend-resource-hub", "frontend-worker"}
NATIVE = set(SERVICES) - CORE
MIGRATIONS = {
    "live_runtime_api": (
        "V20261119_01__workspace_default_preference.sql",
        "V20261126_01__resource_grant_effective_at.sql",
        "V20261126_02__user_token_billing_role.sql",
        "V20261127_01__identity_validity.sql",
        "V20261201_01__api_current_entity_columns.sql",
        "V20261203_01__agent_stage_checkpoint.sql",
        "V20261204_01__external_auth.sql",
        "V20261204_02__auth_oidc_flow.sql",
        "V20261204_03__auth_oidc_logout.sql",
        "V20261210_01__agent_analysis_deadline.sql",
    ),
    "live_runtime_mcp": (
        "V20261123_01__optional_template_supply.sql",
        "V20261201_02__mcp_server_current_entity_columns.sql",
    ),
    "chatchat_news": (),
}
