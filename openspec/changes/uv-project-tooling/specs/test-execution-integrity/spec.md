# test-execution-integrity

## MODIFIED Requirements

### Requirement: REQ-28 The tooling preflight runs where the tooling is used

The repository SHALL provide one setup command that installs the externally
managed tools and synchronizes the Python project. The local loop and CI SHALL
run that command before the gate suite.

A missing external tool or Python dependency SHALL fail the command that uses
it. The repository SHALL NOT maintain a second preflight implementation beside
mise and uv.

#### Scenario: A tool is missing on a runner

- **Given** a CI job did not run the repository setup command
- **And** one of the tools is absent
- **When** the gate suite runs
- **Then** the job fails at the command that needs the missing tool
- **And** the failure names the tool
