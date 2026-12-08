package com.ragworkbench.storage.repo;

import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "rag.mode", havingValue = "live")
@MapperScan(basePackageClasses = StorageMappers.class, annotationClass = Mapper.class)
class MysqlMapperConfiguration {}
