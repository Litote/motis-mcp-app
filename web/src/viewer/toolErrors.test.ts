import { describe, expect, it } from "vitest";
import { toolErrorMessage } from "./toolErrors";

describe("toolErrorMessage", () => {
  it("tells the errors a user can meet", () => {
    expect(toolErrorMessage('No place found for "zzzqx"')).toBe("No place found for “zzzqx”.");
    expect(toolErrorMessage("MOTIS error: query time 2027-03-20 09:00 is outside of loaded timetable window [2026-11-22 00:00, 2027-03-13 00:00[")).toBe(
      "The timetables are only known from November 22, 2026 to March 12, 2027.",
    );
    expect(toolErrorMessage('MOTIS error: unknown feed id ""')).toBe("No stop with departures at this place.");
    expect(toolErrorMessage("Invalid argument: 'time' must be an ISO-8601 date-time")).toBe("The date or time is not valid.");
    expect(toolErrorMessage("Tool call failed: Failed to fetch")).toBe("Server unreachable: check the network connection");
  });

  it("keeps the others", () => {
    // the date and time are valid
    expect(toolErrorMessage("Invalid argument: 'until' must be at most 24 h after 'time'")).toBe("Invalid argument: 'until' must be at most 24 h after 'time'");
    expect(toolErrorMessage("Invalid argument: 'count' must be between 1 and 100")).toBe("Invalid argument: 'count' must be between 1 and 100");
  });
});
