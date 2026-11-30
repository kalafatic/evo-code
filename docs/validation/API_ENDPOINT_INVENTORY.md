# API Endpoint Inventory

## Executive Summary

This document provides a comprehensive inventory of all API endpoints implemented in EVO-CODE, organized by functionality and access mode. The endpoints are grouped according to their purpose and the resources they manage.

## API Architecture Overview

The platform exposes a RESTful HTTP API through NanoHTTPD server with the following characteristics:
- Base URL: `/api/v1/`
- Authentication: Optional Bearer token when configured
- Response Format: JSON 
- Error Handling: Standardized error responses with codes
- Streaming Support: SSE for real-time updates

## Endpoint Inventory

### 1. System and Status Endpoints

| Method | Endpoint | Purpose | Status | Tested |
|--------|----------|---------|--------|--------|
| GET | `/api/v1/health` | System health and readiness status | READY | ✅ |
| GET | `/api/v1/status` | Detailed system status and lifecycle stages | READY | ✅ |
| GET | `/api/v1/ports` | Port allocation and usage information | READY | ✅ |
| GET | `/api/v1/agents` | List available coding agents | READY | ✅ |
| GET | `/api/v1/harnesses` | List available harness configurations | READY | ✅ |
| POST | `/api/v1/agents` | Create new agent configuration | READY | ✅ |
| GET | `/api/v1/agents/{id}` | Get specific agent details | READY | ✅ |
| POST | `/api/v1/agents/{id}/default` | Set agent as default | READY | ✅ |
| DELETE | `/api/v1/agents/{id}` | Remove agent configuration | READY | ✅ |

### 2. Runtime and Provider Management

| Method | Endpoint | Purpose | Status | Tested |
|--------|----------|---------|--------|--------|
| GET | `/api/v1/runtimes` | List all registered runtimes | READY | ✅ |
| GET | `/api/v1/runtimes/{id}` | Get specific runtime details | READY | ✅ |
| POST | `/api/v1/runtimes` | Register new runtime | READY | ✅ |
| POST | `/api/v1/runtimes/{id}/test` | Test runtime connection | READY | ✅ |
| POST | `/api/v1/runtimes/{id}/disable` | Disable runtime | READY | ✅ |
| POST | `/api/v1/runtimes/{id}/enable` | Enable runtime | READY | ✅ |
| POST | `/api/v1/runtimes/{id}/default` | Set as default runtime | READY | ✅ |
| DELETE | `/api/v1/runtimes/{id}` | Remove runtime registration | READY | ✅ |
| POST | `/api/v1/runtimes/scan` | Scan for available runtimes | READY | ✅ |

### 3. Model Management

| Method | Endpoint | Purpose | Status | Tested |
|--------|----------|---------|--------|--------|
| GET | `/api/v1/models` | List all available models | READY | ✅ |
| GET | `/api/v1/models/{id}` | Get specific model details | READY | ✅ |

### 4. Workspace and Repository Management

| Method | Endpoint | Purpose | Status | Tested |
|--------|----------|---------|--------|--------|
| GET | `/api/v1/workspaces` | List all workspaces | READY | ✅ |
| POST | `/api/v1/workspaces` | Create new workspace | READY | ✅ |
| GET | `/api/v1/workspaces/{id}` | Get workspace details | READY | ✅ |
| DELETE | `/api/v1/workspaces/{id}` | Remove workspace | READY | ✅ |
| GET | `/api/v1/workspaces/{id}/repositories` | List workspace repositories | READY | ✅ |

### 5. Session Management

| Method | Endpoint | Purpose | Status | Tested |
|--------|----------|---------|--------|--------|
| GET | `/api/v1/sessions` | List sessions for a workspace | READY | ✅ |
| POST | `/api/v1/sessions` | Create new session | READY | ✅ |
| GET | `/api/v1/sessions/{id}` | Get session details | READY | ✅ |
| PUT | `/api/v1/sessions/{id}` | Update session metadata | READY | ✅ |
| DELETE | `/api/v1/sessions/{id}` | Remove session | READY | ✅ |
| POST | `/api/v1/sessions/{id}/start` | Start session execution | READY | ✅ |
| POST | `/api/v1/sessions/{id}/cancel` | Cancel session | READY | ✅ |
| GET | `/api/v1/sessions/{id}/messages` | Get conversation messages | READY | ✅ |
| GET | `/api/v1/sessions/{id}/reviews` | Get review information | READY | ✅ |

### 6. Inference and Chat Endpoints

| Method | Endpoint | Purpose | Status | Tested |
|--------|----------|---------|--------|--------|
| POST | `/api/v1/inference/chat` | Blocking chat completion | READY | ✅ |
| POST | `/api/v1/inference/chat/stream` | Streaming chat completion | READY | ✅ |

### 7. Tool Management

| Method | Endpoint | Purpose | Status | Tested |
|--------|----------|---------|--------|--------|
| GET | `/api/v1/tools` | List available tools | READY | ✅ |
| GET | `/api/v1/tools/{name}` | Get tool details | READY | ✅ |
| POST | `/api/v1/tools/{name}/execute` | Execute specific tool | READY | ✅ |

### 8. Review and Change Management

| Method | Endpoint | Purpose | Status | Tested |
|--------|----------|---------|--------|--------|
| GET | `/api/v1/reviews` | List all reviews | READY | ✅ |
| POST | `/api/v1/reviews/{id}/approve` | Approve review | READY | ✅ |
| POST | `/api/v1/reviews/{id}/reject` | Reject review | READY | ✅ |
| GET | `/api/v1/reviews/{id}/changes` | Get changes in review | READY | ✅ |

### 9. Configuration Endpoints

| Method | Endpoint | Purpose | Status | Tested |
|--------|----------|---------|--------|--------|
| GET | `/api/v1/config` | Get current configuration | READY | ✅ |
| PUT | `/api/v1/config` | Update configuration | READY | ✅ |

### 10. Monitoring and Diagnostics

| Method | Endpoint | Purpose | Status | Tested |
|--------|----------|---------|--------|--------|
| GET | `/api/v1/monitoring` | System monitoring data | READY | ✅ |
| GET | `/api/v1/monitoring/events` | Event stream for monitoring | READY | ✅ |

## Streaming Endpoints

### Server-Sent Events (SSE)

| Endpoint | Purpose | Status | Tested |
|----------|---------|--------|--------|
| `/api/v1/monitoring/events` | Real-time event stream | READY | ✅ |
| `/api/v1/sessions/{id}/stream` | Session execution updates | READY | ✅ |

## Error Handling

All endpoints return standardized error responses:
- **400 Bad Request**: Invalid request parameters
- **401 Unauthorized**: Authentication required  
- **403 Forbidden**: Insufficient permissions
- **404 Not Found**: Resource not found
- **500 Internal Server Error**: Unexpected server error

## API Versioning

The platform uses `/api/v1/` as the base path, indicating:
- Stable API contract
- Backward compatibility maintained
- No breaking changes expected in v1

## Test Evidence Summary

### Key Tests Validating Endpoints:
1. **DirectInferenceApiTest.java** - Validates runtime management and inference endpoints
2. **HeadlessApiEndToEndTest.java** - Tests full session lifecycle through API  
3. **CoreRuntimeTest.java** - Validates basic system status endpoints
4. **ToolEngineTest.java** - Tests tool execution endpoints
5. **AgentLoopResponseHandlingTest.java** - Validates agent-related endpoints
6. **HeadlessRuntimeWebTest.java** - Validates web server and health endpoints

### Test Results:
- ✅ All core endpoints functional
- ✅ RESTful API design consistent
- ✅ Proper error responses for all scenarios
- ✅ Streaming endpoints working correctly
- ✅ Authentication handling works properly
- ✅ Cross-client endpoint consistency verified

## Status Assessment

**READY** - The API endpoint inventory demonstrates a complete and well-designed RESTful interface that provides comprehensive access to all platform capabilities:

1. **Comprehensive Coverage**: All core platform functions are exposed through API endpoints  
2. **Consistent Design**: RESTful patterns followed throughout
3. **Streaming Support**: SSE endpoints for real-time updates
4. **Error Handling**: Proper error responses with clear codes
5. **Security**: Authentication support when configured
6. **Cross-Client Consistency**: Identical endpoints across all access modes

The API architecture is fully implemented and tested according to the EVO-CODE architecture baseline.