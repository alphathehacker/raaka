# SPDX-License-Identifier: Apache-2.0
"""Adapts Raaka's AndroidControllerFoundation into NOCA `android_use` Pydantic AI tools."""

from __future__ import annotations

from typing import Any, Literal

from pydantic_ai import ModelRetry, RunContext

from .android_controller import AndroidControllerFoundation
from .protocol import AndroidActionType, ErrorCode, ProtocolError


class NOCAAndroidClient:
    """Attached as `ServiceClients.android` when running NOCA tasks in `android_use` mode."""

    def __init__(
        self,
        controller: AndroidControllerFoundation,
        session_id: str,
        *,
        task_id: str | None = None,
        device_id: str | None = None,
    ):
        self.controller = controller
        self.session_id = session_id
        self.task_id = task_id
        self.device_id = device_id

    async def _call(
        self,
        action: AndroidActionType,
        *,
        arguments: dict[str, Any] | None = None,
        state_id: str | None = None,
        timeout_ms: int | None = None,
        user_approved: bool = False,
    ) -> dict[str, Any]:
        try:
            result = await self.controller.execute(
                self.session_id,
                action,
                arguments=arguments or {},
                state_id=state_id,
                task_id=self.task_id,
                timeout_ms=timeout_ms,
                user_approved=user_approved,
            )
        except ProtocolError as err:
            if err.code == ErrorCode.STATE_STALE:
                raise ModelRetry(
                    f"Screen state is stale ({err.message}). Call get_accessibility_tree or get_screen_state first."
                ) from None
            return {
                "ok": False,
                "executed": False,
                "action": action.value,
                "error": {"code": err.code.value, "message": err.message, "retryable": err.retryable},
            }

        payload = result.model_dump(mode="json")
        err_obj = result.error
        if err_obj is not None and err_obj.code == ErrorCode.STATE_STALE:
            raise ModelRetry(
                f"Screen state is stale ({err_obj.message}). Refresh screen state with get_accessibility_tree before retrying."
            )
        return payload

    async def observe_state(self) -> dict[str, Any]:
        """Used by NOCA Orchestrator._target_state() for recovery binding."""
        result = await self._call(AndroidActionType.GET_SCREEN_STATE)
        screen = result.get("screen_state") or {}
        return {
            "device_id": self.device_id,
            "package_name": screen.get("package_name", ""),
            "width_px": screen.get("width_px", 0),
            "height_px": screen.get("height_px", 0),
            "orientation": screen.get("orientation", "unknown"),
        }

    def tools(self) -> list[Any]:
        """Return typed async tool functions for NOCA's `android_use` profile."""

        async def get_screen_state() -> dict[str, Any]:
            """Inspect the foreground app, dimensions, orientation, and get a fresh state_id."""
            return await self._call(AndroidActionType.GET_SCREEN_STATE)

        async def get_accessibility_tree() -> dict[str, Any]:
            """Read the redacted, indexed accessibility UI tree (@e1, @e2, ...) and get a fresh state_id."""
            return await self._call(AndroidActionType.GET_ACCESSIBILITY_TREE)

        async def capture_screenshot() -> dict[str, Any]:
            """Capture an on-demand PNG screenshot if the user granted MediaProjection consent."""
            return await self._call(AndroidActionType.CAPTURE_SCREENSHOT)

        async def list_installed_apps(query: str | None = None) -> dict[str, Any]:
            """List launchable installed Android applications, optionally filtered by name or package."""
            args = {"query": query} if query else {}
            return await self._call(AndroidActionType.LIST_INSTALLED_APPS, arguments=args)

        async def open_app(
            ctx: RunContext[Any],
            package_name: str | None = None,
            app_name: str | None = None,
        ) -> dict[str, Any]:
            """Open an Android app by exact package_name or fuzzy app_name and return verified post-launch state."""
            if not package_name and not app_name:
                raise ModelRetry("Provide either package_name or app_name.")
            args: dict[str, Any] = {}
            if package_name:
                args["package_name"] = package_name
            if app_name:
                args["app_name"] = app_name
            return await self._call(
                AndroidActionType.OPEN_APP,
                arguments=args,
                user_approved=bool(ctx.tool_call_approved),
            )

        async def tap_element(
            ctx: RunContext[Any],
            state_id: str,
            element_id: str | None = None,
            text: str | None = None,
            content_description: str | None = None,
            resource_id: str | None = None,
        ) -> dict[str, Any]:
            """Tap a visible UI element using a fresh state_id and semantic selector (prefer element_id '@eN')."""
            args: dict[str, Any] = {}
            if element_id:
                args["element_id"] = element_id
            if text:
                args["text"] = text
            if content_description:
                args["content_description"] = content_description
            if resource_id:
                args["resource_id"] = resource_id
            if not args:
                raise ModelRetry("Provide element_id, text, content_description, or resource_id.")
            return await self._call(
                AndroidActionType.TAP_ELEMENT,
                arguments=args,
                state_id=state_id,
                user_approved=bool(ctx.tool_call_approved),
            )

        async def tap_coordinates(
            ctx: RunContext[Any],
            state_id: str,
            x: float,
            y: float,
            duration_ms: int = 80,
        ) -> dict[str, Any]:
            """Fallback tap at screen coordinates (x, y) using a fresh state_id when semantic targeting is unavailable."""
            return await self._call(
                AndroidActionType.TAP_COORDINATES,
                arguments={"x": x, "y": y, "duration_ms": duration_ms},
                state_id=state_id,
                user_approved=bool(ctx.tool_call_approved),
            )

        async def swipe(
            ctx: RunContext[Any],
            state_id: str,
            start_x: float,
            start_y: float,
            end_x: float,
            end_y: float,
            duration_ms: int = 350,
        ) -> dict[str, Any]:
            """Swipe from (start_x, start_y) to (end_x, end_y) using a fresh state_id."""
            return await self._call(
                AndroidActionType.SWIPE,
                arguments={
                    "start_x": start_x,
                    "start_y": start_y,
                    "end_x": end_x,
                    "end_y": end_y,
                    "duration_ms": duration_ms,
                },
                state_id=state_id,
                user_approved=bool(ctx.tool_call_approved),
            )

        async def scroll(
            ctx: RunContext[Any],
            state_id: str,
            direction: Literal["down", "up", "left", "right"] = "down",
        ) -> dict[str, Any]:
            """Scroll the current screen (prefers semantic scroll, falls back to bounded gesture swipe)."""
            return await self._call(
                AndroidActionType.SCROLL,
                arguments={"direction": direction},
                state_id=state_id,
                user_approved=bool(ctx.tool_call_approved),
            )

        async def type_text(
            ctx: RunContext[Any],
            state_id: str,
            text: str,
            element_id: str | None = None,
            resource_id: str | None = None,
        ) -> dict[str, Any]:
            """Type text into an editable field using a fresh state_id. Password/OTP fields are strictly blocked."""
            args: dict[str, Any] = {"text": text}
            if element_id:
                args["element_id"] = element_id
            if resource_id:
                args["resource_id"] = resource_id
            return await self._call(
                AndroidActionType.TYPE_TEXT,
                arguments=args,
                state_id=state_id,
                user_approved=bool(ctx.tool_call_approved),
            )

        async def press_back(ctx: RunContext[Any]) -> dict[str, Any]:
            """Press the Android Back button and return the resulting screen state."""
            return await self._call(
                AndroidActionType.PRESS_BACK,
                user_approved=bool(ctx.tool_call_approved),
            )

        async def press_home(ctx: RunContext[Any]) -> dict[str, Any]:
            """Press the Android Home button and return the launcher screen state."""
            return await self._call(
                AndroidActionType.PRESS_HOME,
                user_approved=bool(ctx.tool_call_approved),
            )

        async def verify_screen_state(
            expected_package: str | None = None,
            expected_text: str | None = None,
            absent_text: str | None = None,
            expected_checked: bool | None = None,
            expect_state_change: bool = False,
        ) -> dict[str, Any]:
            """Verify explicit post-conditions against the live screen before reporting success."""
            args: dict[str, Any] = {}
            if expected_package is not None:
                args["expected_package"] = expected_package
            if expected_text is not None:
                args["expected_text"] = expected_text
            if absent_text is not None:
                args["absent_text"] = absent_text
            if expected_checked is not None:
                args["expected_checked"] = expected_checked
            if expect_state_change:
                args["expect_state_change"] = True
            return await self._call(AndroidActionType.VERIFY_SCREEN_STATE, arguments=args)

        return [
            get_screen_state,
            get_accessibility_tree,
            capture_screenshot,
            list_installed_apps,
            open_app,
            tap_element,
            tap_coordinates,
            swipe,
            scroll,
            type_text,
            press_back,
            press_home,
            verify_screen_state,
        ]
