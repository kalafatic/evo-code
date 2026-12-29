# Functional Validation Plan for EVO-CODE

## Executive Summary

This document outlines the comprehensive functional validation plan for the EVO-CODE platform, following the established architecture baseline. The validation covers all aspects of the platform including application lifecycle, integration points with ENR, Ollama compatibility, and cross-mode consistency.

## Phase A - Architecture and Environment Discovery

### 1. Repository Structure Analysis

The repository contains a complete OSGi-based Eclipse RCP platform with the following key components:

- **Core Bundles**: eu.kalafatic.evocode.core, eu.kalafatic.dode.config, eu.kalafatic.evocode.repositories, eu.kalafatic.evocode.persistence, eu.kalafatic.evocode.harness, eu.kalafatic.evocode.java.tooling
- **Runtime Bundles**: eu.kalafatic.evocode.server (headless server), eu.kalafatic.evocode.ui (RCP UI)
- **Client Bundles**: eu.kalafatic.evocode.client, eu.kalafatic.evocode.cli
- **Test Bundles**: eu.kalafatic.evocode.tests

### 2. Architecture Verification

The platform implements the documented architecture with:
- One shared core providing domain services
- Three access modes: RCP, Web, and Headless Server
- Proper separation of concerns between presentation, application, domain, and infrastructure layers
- OSGi service registration without Declarative Services (DS)

### 3. Build Environment

The current build environment requires:
- Java 21 (but configuration is set to JavaSE-25)
- Maven 3.9.12 with Tycho 5.0.4
- Eclipse 2025-12 target platform
- Target platform configuration needs correction for Java version

## Phase B - Application Lifecycle and Operating Modes

### B1. Headless Lifecycle Validation

**Test Objectives:**
- Clean startup without SWT dependencies
- Correct service initialization  
- API availability at standard ports
- Provider initialization and tool registration
- Session creation and task execution
- Graceful shutdown and restart behavior

**Validation Criteria:**
- No SWT classes loaded during headless startup
- Server binds to correct HTTP port (58080)
- All core services initialized properly
- Session persistence works correctly
- No resource leaks or thread issues

### B2. Web Lifecycle Validation

**Test Objectives:**
- Browser accessibility of web interface
- Correct frontend loading and rendering
- API connectivity verification
- Session persistence in browser environment
- Streaming response handling
- Error presentation and recovery

**Validation Criteria:**
- Web UI loads correctly in browser
- All REST endpoints accessible
- SSE event streaming functional
- Cross-session consistency maintained
- Responsive design works properly

### B3. CLI Lifecycle Validation

**Test Objectives:**
- CLI startup without application core initialization
- Server connectivity verification
- Status command functionality
- Task submission and streaming output
- Connection loss handling
- Reconnection behavior

**Validation Criteria:**
- CLI can connect to running server
- No duplicate service initialization in CLI
- Commands execute correctly
- Proper error reporting

### B4. RCP Lifecycle Validation

**Test Objectives:**
- Native application startup
- Service initialization and UI rendering
- Shared service availability
- API server availability from RCP
- AI execution capability
- UI closure and service shutdown

**Validation Criteria:**
- RCP workbench launches correctly
- All services available in UI context
- Consistent behavior across all access modes
- Proper session handling between modes

### B5. Cross-Mode Consistency

**Test Objectives:**
- Equivalent tasks executed through all modes
- Consistent provider configuration
- Same model selection behavior
- Uniform tool registry usage
- Identical workspace semantics
- Consistent session behavior

## Phase C - ENR Integration Validation

### C1. ENR Discovery

**Test Objectives:**
- Endpoint discovery and configuration loading
- Connectivity verification
- Runtime status reporting
- Model listing capabilities
- Error handling for unavailable endpoints

### C2. Model Discovery

**Test Objectives:**
- Available models detection
- Model identifiers validation
- Selection behavior verification
- Missing model handling
- Metadata consistency

### C3. Real Inference

**Test Objectives:**
- Request submission and response processing
- Correct model selection
- Prompt delivery verification
- Response generation quality
- Token counting and timing
- Error handling for various scenarios

### C4. Streaming Validation

**Test Objectives:**
- Stream initialization and chunk processing
- Completion detection
- Cancellation handling
- Resource cleanup verification

## Phase D - Ollama Provider Compatibility

### D1. Connection Testing

**Test Objectives:**
- Base URL configuration validation
- Connection establishment and status
- Version discovery capabilities
- Error handling for connection failures
- Recovery after restart

### D2. Model Discovery

**Test Objectives:**
- Model listing functionality
- Identifier consistency
- Tag and metadata verification
- Availability detection

### D3. Model Lifecycle

**Test Objectives:**
- Model pull functionality
- Download progress tracking
- Completion handling
- Failure recovery

### D4. Chat API Compatibility

**Test Objectives:**
- /api/tags endpoint validation
- /api/chat endpoint compatibility
- /api/show endpoint verification
- /api/pull endpoint support

## Phase E - AI Commander and Engineering Harness

### E1. Task Interpretation

**Test Objectives:**
- Natural language request handling
- Task identification and context determination
- Execution strategy selection
- Meaningful response generation

### E2. Agent Execution

**Test Objectives:**
- Agent registration and discovery
- Configuration and execution lifecycle
- Context propagation verification
- Result and failure handling

### E3. Tool Registry

**Test Objectives:**
- Tool registration and discovery
- Input schema validation
- Parameter validation
- Execution and result propagation
- Error reporting capability

### E4. Terminal Execution

**Test Objectives:**
- Working directory handling
- Command execution verification
- Output processing
- Exit code handling
- Timeout and termination

### E5. Filesystem Operations

**Test Objectives:**
- Directory listing and file discovery
- File reading and creation
- Modification and deletion capabilities
- Search functionality
- Encoding and error handling

## Phase F - Workspace and Session Management

### Test Objectives:
- Workspace initialization and persistence
- Directory selection and path handling
- File discovery and normalization
- Session creation and restoration
- Concurrent session handling
- Conversation management

## Phase G - API and Communication Contracts

### Test Objectives:
- Endpoint discovery and validation
- API versioning and compatibility
- Request and response structure verification
- Error responses testing
- Streaming capability
- Session handling verification

## Phase H - Web and RCP User Experience

### Test Objectives:
- Application startup and navigation
- Conversation management
- Task input and streaming output
- Tool execution visibility
- Configuration access
- Error presentation
- Loading states and UX consistency

## Phase I - Monitoring, Diagnostics and Observability

### Test Objectives:
- Application lifecycle monitoring
- Server status reporting
- Active session tracking
- Task execution monitoring
- Provider and model selection tracking
- Inference request/response metrics
- Agent activity monitoring
- Error and resource usage visibility

## Phase J - Configuration and Persistence

### Test Objectives:
- Default configuration loading
- Configuration validation
- Environment override handling
- Provider configuration persistence
- Model configuration management
- Session persistence verification

## Phase K - Build and Automated Testing

### Test Objectives:
- Maven build success
- Bundle compilation verification
- Dependency resolution
- Product assembly testing
- Packaging and launch configuration
- Unit test execution
- Integration test coverage

## Phase L - EVO Family Integration Readiness

### Test Objectives:
- DStudio readiness assessment
- TRYST integration validation
- Evolution platform compatibility
- ENR integration contract verification

## Phase M - Defect Repair

### Priority Areas:
1. Application startup failures
2. Incorrect service lifecycle
3. Headless/SWT dependencies  
4. API failures
5. ENR inference failures
6. Ollama compatibility failures
7. Provider switching issues
8. Agent execution problems
9. Tool execution verification
10. Terminal execution functionality
11. Filesystem operations
12. Session persistence
13. Frontend/backend consistency
14. Resource leaks
15. Monitoring accuracy

## Implementation Approach

The validation will be conducted in the following sequence:

1. **Phase A**: Establish baseline architecture documentation
2. **Phase B**: Validate core application lifecycle and operating modes  
3. **Phase C**: Verify ENR integration chain
4. **Phase D**: Test Ollama provider compatibility
5. **Phase E**: Execute AI Commander and engineering harness validation
6. **Phase F**: Validate workspace and session management
7. **Phase G**: API contract verification
8. **Phase H**: User experience validation
9. **Phase I**: Monitoring and diagnostics verification
10. **Phase J**: Configuration and persistence testing
11. **Phase K**: Build and automated testing
12. **Phase L**: EVO Family integration readiness
13. **Phase M**: Defect repair and regression testing

## Expected Outcomes

Upon successful completion of all validation phases, the platform will demonstrate:
- Complete functionality across all access modes
- Robust ENR integration chain
- Ollama API compatibility
- Consistent behavior between all interfaces
- Proper lifecycle management
- Comprehensive monitoring capabilities
- Reliable configuration and persistence
- Full EVO Family integration readiness