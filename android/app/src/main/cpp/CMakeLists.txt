cmake_minimum_required(VERSION 3.22.1)
project(hieumusic_discord LANGUAGES CXX)

find_package(discord_partner_sdk REQUIRED CONFIG)

add_library(hieumusic_discord SHARED discord_bridge.cpp)
target_compile_features(hieumusic_discord PRIVATE cxx_std_17)
target_compile_options(hieumusic_discord PRIVATE -Wall -Wextra -fexceptions -frtti)
find_library(log-lib log)

target_link_libraries(hieumusic_discord
    PRIVATE
    discord_partner_sdk::discord_partner_sdk
    ${log-lib}
)
