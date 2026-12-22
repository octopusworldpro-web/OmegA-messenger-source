cmake_minimum_required(VERSION 3.22.1)
project(omega_node_bridge LANGUAGES CXX)

if(NOT EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libnode.so")
    message(FATAL_ERROR "Missing embedded Node.js libnode.so for ABI ${ANDROID_ABI}")
endif()

add_library(node SHARED IMPORTED)
set_target_properties(node PROPERTIES
    IMPORTED_LOCATION "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libnode.so"
)

add_library(omega-node SHARED node_bridge.cpp)
target_include_directories(omega-node PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/libnode/include/node")
target_compile_features(omega-node PRIVATE cxx_std_20)
find_library(log-lib log)
find_library(android-lib android)
target_link_libraries(omega-node PRIVATE node ${log-lib} ${android-lib})
