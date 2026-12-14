"""Migrate the existing analysis execution grant to OpenCode's scoped Python tool."""


def grant_python(config):
    if "tenants" not in config:
        return config
    tenants = dict(config["tenants"])
    for tenant, policy in tenants.items():
        tools = policy.get("tools", [])
        if "run_commands" in tools and "python_execute" not in tools:
            tenants[tenant] = dict(policy, tools=[*tools, "python_execute"])
    return dict(config, tenants=tenants)
