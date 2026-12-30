package com.perry.nametagapi.impl;

/** 同一宿主上的全部标签共用一种跟随方式。 */
public enum FollowMode {
    /** 默认模式。一般实体使用乘客，载具、已有乘客的宿主等使用位置同步。 */
    AUTO,
    /** 在客户端把虚拟实体加到宿主的乘客列表。 */
    PASSENGER,
    /** 由服务端同步虚拟实体的位置，不占用乘客位。 */
    POSITION
}
