"""Screenshot adapter for an approved mobile-use session."""

from . import APIError, Client


def computer_screenshot(observation: dict) -> dict:
    image = observation.get("image") or {}
    mime, data = image.get("mime"), image.get("data")
    if mime not in ("image/png", "image/jpeg") or not data:
        raise ValueError("The operation did not return a screenshot.")
    return {"type": "computer_screenshot", "image_url": f"data:{mime};base64,{data}", "detail": "original"}


class ComputerDriver:
    """Synchronous OpenAI ComputerToolset driver. The caller owns approvals and cleanup."""

    def __init__(self, client: Client, session_id: str):
        self._client = client
        self._session_id = session_id
        self._frame: dict | None = None

    def run(self, actions=(), *, tree: bool = False, operation_id: str | None = None) -> dict:
        payload = [
            action if isinstance(action, dict) else action.model_dump(exclude_none=True, mode="json")
            for action in actions
        ]
        frame, self._frame = self._frame, None
        result = self._client.computer(
            self._session_id, payload, frame=frame, tree=tree, operation_id=operation_id,
        )
        observation = result.get("observation") or {}
        if result["state"] != "succeeded" or not observation.get("image"):
            fault = result.get("error") or {}
            raise APIError(409, fault.get("code", result["state"]), fault.get("message", "Observe again before sending more input."))
        self._frame = observation
        return observation

    def screenshot(self) -> dict:
        return computer_screenshot(self.run())

    def click(self, action) -> None:
        self.run([action])

    def double_click(self, action) -> None:
        self.run([action])

    def drag(self, action) -> None:
        self.run([action])

    def move(self, action) -> None:
        self.run([action])

    def scroll(self, action) -> None:
        self.run([action])

    def keypress(self, action) -> None:
        self.run([action])

    def type(self, action) -> None:
        self.run([action])

    def wait(self, action) -> None:
        self.run([action])
