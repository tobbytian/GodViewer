cmake_minimum_required(VERSION 3.22.1)
project("gv_flutter_hook")

find_package(shadowhook REQUIRED CONFIG)

add_library(gv_flutter_hook SHARED
    gv_flutter_hook.cpp
)

target_compile_features(gv_flutter_hook PRIVATE cxx_std_17)
target_compile_options(gv_flutter_hook PRIVATE -Wall -Wextra -fvisibility=hidden)

find_library(log-lib log)

target_link_libraries(gv_flutter_hook
    shadowhook::shadowhook
    ${log-lib}
)
