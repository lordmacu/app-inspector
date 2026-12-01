cmake_minimum_required(VERSION 3.22)
project(inspector CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(inspector SHARED src/agent.cpp src/sig.cpp src/filter.cpp src/wire.cpp)
target_include_directories(inspector PRIVATE include src)

if(INSPECTOR_TESTS)
  add_executable(agent_tests test/test_main.cpp test/sig_test.cpp test/filter_test.cpp test/wire_test.cpp test/ring_test.cpp src/sig.cpp src/filter.cpp src/wire.cpp)
  target_include_directories(agent_tests PRIVATE src third_party)
endif()
