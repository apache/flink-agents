/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.flink.agents.api.yaml.spec;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.introspect.Annotated;
import com.fasterxml.jackson.databind.introspect.AnnotatedParameter;
import com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.apache.flink.agents.api.annotation.Internal;

import java.io.IOException;
import java.util.List;

/** Jackson input rules shared by the YAML loader and nested spec readers. */
@Internal
public final class YamlMapper {
    private YamlMapper() {}

    public static ObjectMapper create() {
        ObjectMapper mapper = new ObjectMapper(new YAMLFactory());
        mapper.coercionConfigFor(String.class)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        mapper.setAnnotationIntrospector(new SpecProperties());
        return mapper;
    }

    private static final class SpecProperties extends JacksonAnnotationIntrospector {
        @Override
        public Object findDeserializer(Annotated member) {
            Object declared = super.findDeserializer(member);
            if (declared != null || !(member instanceof AnnotatedParameter)) {
                return declared;
            }
            JsonProperty property = member.getAnnotation(JsonProperty.class);
            if (property == null) {
                return null;
            }
            if (member.getRawType() == List.class) {
                JsonSetter setter = member.getAnnotation(JsonSetter.class);
                if (setter != null && setter.nulls() == Nulls.SET) {
                    // Let Jackson handle nullable lists and their element null policy.
                    return null;
                }
                return new SpecValue(member.getType());
            }
            if (member.getRawType() == String.class
                    && (property.required() || !property.defaultValue().isEmpty())) {
                return new SpecValue(member.getType());
            }
            return null;
        }
    }

    // Jackson's Nulls.FAIL also rejects omitted creator arguments. Handle absence separately
    // so constructors can apply defaults while still rejecting explicit nulls where required.
    private static final class SpecValue extends JsonDeserializer<Object> {
        private final JavaType type;

        SpecValue(JavaType type) {
            this.type = type;
        }

        @Override
        public Object getAbsentValue(DeserializationContext context) {
            return null;
        }

        @Override
        public Object getNullValue(DeserializationContext context) throws JsonMappingException {
            return context.reportInputMismatch(type, "Explicit null is not allowed");
        }

        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            Object value = context.readValue(parser, type);
            if (value instanceof List && ((List<?>) value).contains(null)) {
                return context.reportInputMismatch(type, "List entries cannot be null");
            }
            return value;
        }
    }
}
