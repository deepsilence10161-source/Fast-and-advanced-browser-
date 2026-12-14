class AgentBrowserError(Exception):
    """Base error with a message that is safe to return to an authenticated client."""


class ConfigurationError(AgentBrowserError):
    pass


class ProfileNotFound(AgentBrowserError):
    pass


class ProfileAlreadyExists(AgentBrowserError):
    pass


class BrowserUnavailable(AgentBrowserError):
    pass


class TabNotFound(AgentBrowserError):
    pass


class InvalidRequest(AgentBrowserError):
    pass


class BackupError(AgentBrowserError):
    pass


class ManualInterventionRequired(AgentBrowserError):
    pass
