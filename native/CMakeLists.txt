cmake_minimum_required(VERSION 3.22.1)
project(opendrive_native LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# TODO: Add adapter wrapper targets and upstream native sources after auditing
# their build requirements. Do not compile entire upstream Android apps here.
